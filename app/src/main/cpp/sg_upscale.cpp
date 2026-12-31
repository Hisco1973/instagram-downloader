/*
 * v1.2.0 SocialGrab: motore nativo "Rendi 4K".
 * Upscale 4x di una foto AndroidBitmap con la rete ESRGAN 4x-UltraSharp
 * (ncnn, compute Vulkan), a tile con prepadding replicato ai bordi.
 * JNI per com.socialgrab.app.upscale.UpscaleNative.
 *
 * v1.2.6 (richiesta di Ale: la catena promessa era deblur -> upscale ->
 * micro-contrasto, il deblur era stato rimandato): CATENA COMPLETA.
 * - deblur NAFNet (stessa dimensione, RGB in [0,1], tile 192 + prepad 32;
 *   il modello viene convertito in ncnn dalla CI, se manca si salta)
 * - upscale 4x 4x-UltraSharp (tile 128 + prepad 10)
 * - micro-contrasto finale: unsharp mask a due raggi + saturazione leggera
 */
#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <ncnn/net.h>
#include <ncnn/gpu.h>
#include <ncnn/mat.h>
#include <atomic>
#include <cstring>
#include <mutex>
#include <vector>
#include <fcntl.h>
#include <signal.h>
#include <unistd.h>
#include <ucontext.h>

#define LOG_TAG "RENDI4K"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static ncnn::Net g_net;
static std::mutex g_netMutex;
static std::mutex g_runMutex;
static std::atomic<int> g_tilesDone{0};
static std::atomic<int> g_tilesTotal{0};
static bool g_loaded = false;

// v1.2.6: secondo modello, il deblur NAFNet
static ncnn::Net g_debNet;
static std::mutex g_debMutex;
static bool g_debLoaded = false;
// v1.2.6: fase corrente, scritta nel rapporto di crash (dice se era
// deblur, upscale o micro-contrasto quando e' morto)
static const char* g_phase = "upscale";

// v1.2.5: cattura dei crash nativi. I crash dentro questa libreria (SIGSEGV
// e simili) NON passano dal CrashHandler Java: l'app moriva e nel log non
// restava niente (il "chiusa a causa di un bug" del 31/12 alle 00:20, col
// 4K fermo al 7-12%). Il signal handler scrive un rapporto nel file
// registrato da Kotlin e poi lascia morire il processo normalmente (il
// sistema mostra comunque il suo dialog).
static char g_crashPath[512] = {'\0'};
static volatile int g_tileX = -1;
static volatile int g_tileY = -1;
static volatile int g_imgW = -1;
static volatile int g_imgH = -1;

// dentro un signal handler niente malloc/stdio: solo syscall raw
static void sg_write_str(int fd, const char* s) {
    (void) write(fd, s, strlen(s));
}
static void sg_write_int(int fd, long v) {
    char b[24];
    int i = 0;
    if (v < 0) { (void) write(fd, "-", 1); v = -v; }
    if (v == 0) { (void) write(fd, "0", 1); return; }
    while (v > 0 && i < 24) { b[i++] = (char) ('0' + (v % 10)); v /= 10; }
    while (i > 0) (void) write(fd, &b[--i], 1);
}
static void sg_write_hex(int fd, unsigned long v) {
    const char* hex = "0123456789abcdef";
    char b[24];
    int i = 0;
    if (v == 0) { (void) write(fd, "0", 1); return; }
    while (v > 0 && i < 24) { b[i++] = hex[v & 0xf]; v >>= 4; }
    while (i > 0) (void) write(fd, &b[--i], 1);
}

static void sg_crash_handler(int sig, siginfo_t* info, void* uctx) {
    if (g_crashPath[0] != '\0') {
        int fd = open(g_crashPath, O_CREAT | O_TRUNC | O_WRONLY, 0600);
        if (fd >= 0) {
            sg_write_str(fd, "CRASH NATIVO (signal ");
            sg_write_int(fd, sig);
            sg_write_str(fd, ") nel motore 4K, fase: ");
            sg_write_str(fd, g_phase);
            sg_write_str(fd, ", durante il tile x=");
            sg_write_int(fd, g_tileX);
            sg_write_str(fd, " y=");
            sg_write_int(fd, g_tileY);
            sg_write_str(fd, " (immagine ");
            sg_write_int(fd, g_imgW);
            sg_write_str(fd, "x");
            sg_write_int(fd, g_imgH);
            sg_write_str(fd, ", tile n.");
            sg_write_int(fd, g_tilesDone.load());
            sg_write_str(fd, " di ");
            sg_write_int(fd, g_tilesTotal.load());
            sg_write_str(fd, "). Indirizzo del fault: 0x");
            sg_write_hex(fd, (unsigned long) (info ? info->si_addr : 0));
#if defined(__aarch64__)
            sg_write_str(fd, ", PC: 0x");
            sg_write_hex(fd, (unsigned long) (((ucontext_t*) uctx)->uc_mcontext.pc));
#endif
            sg_write_str(fd, "\n");
            close(fd);
        }
    }
    // lascia che il processo muoia come un crash normale
    signal(sig, SIG_DFL);
    raise(sig);
}

static void sg_install_crash_handler() {
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = sg_crash_handler;
    sa.sa_flags = SA_SIGINFO;
    sigaction(SIGSEGV, &sa, nullptr);
    sigaction(SIGBUS, &sa, nullptr);
    sigaction(SIGABRT, &sa, nullptr);
    sigaction(SIGFPE, &sa, nullptr);
}

extern "C" JNIEXPORT void JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_nativeSetCrashReportPath(JNIEnv* env, jobject, jstring jPath) {
    const char* p = env->GetStringUTFChars(jPath, nullptr);
    if (p) {
        strncpy(g_crashPath, p, sizeof(g_crashPath) - 1);
        g_crashPath[sizeof(g_crashPath) - 1] = '\0';
        env->ReleaseStringUTFChars(jPath, p);
    }
    sg_install_crash_handler();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_vulkanOk(JNIEnv*, jobject) {
    return ncnn::get_gpu_count() > 0 ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_progress(JNIEnv*, jobject) {
    int tot = g_tilesTotal.load();
    if (tot <= 0) return 0.0f;
    return (float) g_tilesDone.load() / (float) tot;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_loadModel(JNIEnv* env, jobject, jstring jParam, jstring jBin) {
    std::lock_guard<std::mutex> lk(g_netMutex);
    if (g_loaded) return JNI_TRUE;
    const char* p = env->GetStringUTFChars(jParam, nullptr);
    const char* b = env->GetStringUTFChars(jBin, nullptr);
    g_net.opt.use_vulkan_compute = true;
    g_net.opt.use_fp16_packed = true;
    g_net.opt.use_fp16_storage = true;
    g_net.opt.use_fp16_arithmetic = false;
    g_net.opt.use_int8_storage = false;   // v1.2.7: int8 storage ricomponeva i pesi a 8 bit = colori sfasati
    g_net.opt.use_int8_arithmetic = false;
    bool ok = g_net.load_param(p) == 0 && g_net.load_model(b) == 0;
    env->ReleaseStringUTFChars(jParam, p);
    env->ReleaseStringUTFChars(jBin, b);
    g_loaded = ok;
    if (ok) LOGI("modello 4x-UltraSharp caricato (vulkan)");
    else LOGE("loadModel fallito");
    return ok ? JNI_TRUE : JNI_FALSE;
}

// v1.2.6: carica il modello deblur NAFNet convertito da pnnx. I nomi dei
// blob dipendono dal convertitore (pnnx chiama in0/out0, i modelli storici
// data/output): li provo tutti e se fallisce loggo i nomi REALI per debug
extern "C" JNIEXPORT jboolean JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_loadDeblur(JNIEnv* env, jobject, jstring jParam, jstring jBin) {
    std::lock_guard<std::mutex> lk(g_debMutex);
    if (g_debLoaded) return JNI_TRUE;
    const char* p = env->GetStringUTFChars(jParam, nullptr);
    const char* b = env->GetStringUTFChars(jBin, nullptr);
    g_debNet.opt.use_vulkan_compute = true;
    g_debNet.opt.use_fp16_packed = true;
    g_debNet.opt.use_fp16_storage = true;
    g_debNet.opt.use_fp16_arithmetic = false;
    g_debNet.opt.use_int8_storage = false;   // v1.2.7: idem, niente int8 sul deblur
    g_debNet.opt.use_int8_arithmetic = false;
    bool ok = g_debNet.load_param(p) == 0 && g_debNet.load_model(b) == 0;
    env->ReleaseStringUTFChars(jParam, p);
    env->ReleaseStringUTFChars(jBin, b);
    g_debLoaded = ok;
    if (ok) {
        LOGI("modello deblur NAFNet caricato (vulkan)");
    } else {
        LOGE("loadDeblur fallito, blob del modello:");
        for (const auto& blob : g_debNet.blobs()) LOGE("  blob: %s", blob.name.c_str());
    }
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_upscaleBitmap(
        JNIEnv* env, jobject, jobject bmpIn, jobject bmpOut, jint tilesize, jint prepad) {
    std::lock_guard<std::mutex> runLk(g_runMutex);
    g_phase = "upscale";
    if (!g_loaded) {
        LOGE("modello non caricato");
        return JNI_FALSE;
    }
    AndroidBitmapInfo inInfo, outInfo;
    if (AndroidBitmap_getInfo(env, bmpIn, &inInfo) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (AndroidBitmap_getInfo(env, bmpOut, &outInfo) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (inInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || outInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        LOGE("bitmap non RGBA_8888");
        return JNI_FALSE;
    }
    const int w = (int) inInfo.width;
    const int h = (int) inInfo.height;
    const int W = (int) outInfo.width;
    const int H = (int) outInfo.height;
    g_imgW = w;
    g_imgH = h;
    if (W != w * 4 || H != h * 4) {
        LOGE("bitmap out %dx%d attesa %dx%d", W, H, w * 4, h * 4);
        return JNI_FALSE;
    }
    if (tilesize < 16) tilesize = 128;
    if (prepad < 0) prepad = 0;
    const int p = prepad;

    uint8_t* inPix = nullptr;
    uint8_t* outPix = nullptr;
    if (AndroidBitmap_lockPixels(env, bmpIn, (void**) &inPix) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (AndroidBitmap_lockPixels(env, bmpOut, (void**) &outPix) != ANDROID_BITMAP_RESULT_SUCCESS) {
        AndroidBitmap_unlockPixels(env, bmpIn);
        return JNI_FALSE;
    }

    // buffer RGB dell'immagine con bordo replicato di p pixel (prepadding)
    const int PW = w + 2 * p;
    const int PH = h + 2 * p;
    std::vector<uint8_t> pad((size_t) PW * PH * 3);
    const uint32_t inStride = inInfo.stride;
    for (int y = 0; y < PH; y++) {
        int sy = y - p;
        if (sy < 0) sy = 0;
        if (sy > h - 1) sy = h - 1;
        const uint8_t* src = inPix + (size_t) sy * inStride;
        uint8_t* dst = pad.data() + (size_t) y * PW * 3;
        for (int x = 0; x < PW; x++) {
            int sx = x - p;
            if (sx < 0) sx = 0;
            if (sx > w - 1) sx = w - 1;
            const uint8_t* px = src + (size_t) sx * 4;
            dst[x * 3] = px[0];
            dst[x * 3 + 1] = px[1];
            dst[x * 3 + 2] = px[2];
        }
    }

    int tilesTotal = 0;
    for (int ty = 0; ty < h; ty += tilesize)
        for (int tx = 0; tx < w; tx += tilesize) tilesTotal++;
    g_tilesDone = 0;
    g_tilesTotal = tilesTotal;
    LOGI("upscale %dx%d -> %dx%d, %d tile da %d px", w, h, W, H, tilesTotal, tilesize);

    bool okAll = true;
    for (int ty = 0; ty < h && okAll; ty += tilesize) {
        const int th = (ty + tilesize <= h) ? tilesize : (h - ty);
        for (int tx = 0; tx < w && okAll; tx += tilesize) {
            const int tw = (tx + tilesize <= w) ? tilesize : (w - tx);
            g_tileX = tx;
            g_tileY = ty;
            // FIX v1.2.5, IL CRASH DEL 4K FERMO AL 7-12%: le coordinate del
            // ROI erano SBAGLIATE. Nel buffer paddato il pixel x,y
            // dell'immagine sta a x+p,y+p, quindi il tile con prepadding
            // copre i pixel paddati da tx a tx+tw+2p e da ty a ty+th+2p: il
            // codice passava tx+p e ty+p, cioe' contava il prepadding DUE
            // volte. Nei tile pieni il ROI restava, per puro caso, dentro
            // il buffer ma con il contenuto spostato di 10px; nel tile di
            // BORDO DESTRO invece usciva dal buffer, 1034+76=1110 su 1100,
            // e ncnn moriva: tile 8 di 108 = 7,4% e tile 8 di 63 = 12,7%,
            // ESATTAMENTE le percentuali dei crash di Ale del 31/12.
            ncnn::Mat in = ncnn::Mat::from_pixels_roi(
                pad.data(), ncnn::Mat::PIXEL_RGB, PW, PH, tx, ty, tw + 2 * p, th + 2 * p);
            ncnn::Mat outm;
            {
                std::lock_guard<std::mutex> netLk(g_netMutex);
                ncnn::Extractor ex = g_net.create_extractor();
                if (ex.input("data", in) != 0 || ex.extract("output", outm) != 0) {
                    LOGE("extract fallito al tile %d,%d", tx, ty);
                    okAll = false;
                    break;
                }
            }
            const int ow = tw * 4;
            const int oh = th * 4;
            if (outm.w != (tw + 2 * p) * 4 || outm.h != (th + 2 * p) * 4 || outm.c != 3) {
                LOGE("output inatteso %dx%dx%d", outm.w, outm.h, outm.c);
                okAll = false;
                break;
            }
            // centro del tile scalato, senza il bordo, in un Mat piccolo
            ncnn::Mat center(ow, oh, 3, (size_t) 4);
            for (int c = 0; c < 3; c++) {
                const float* srow = outm.channel(c).row(p * 4) + (size_t) p * 4;
                float* drow = center.channel(c).row(0);
                for (int y = 0; y < oh; y++) {
                    memcpy(drow + (size_t) y * ow, srow + (size_t) y * outm.w, (size_t) ow * sizeof(float));
                }
            }
            // converte in RGBA e scrive le righe nel bitmap di uscita
            std::vector<uint8_t> rgba((size_t) ow * oh * 4);
            center.to_pixels(rgba.data(), ncnn::Mat::PIXEL_RGB2RGBA);
            const uint32_t outStride = outInfo.stride;
            for (int y = 0; y < oh; y++) {
                memcpy(outPix + (size_t) (ty * 4 + y) * outStride + (size_t) tx * 16,
                       rgba.data() + (size_t) y * ow * 4, (size_t) ow * 4);
            }
            g_tilesDone++;
        }
    }

    AndroidBitmap_unlockPixels(env, bmpIn);
    AndroidBitmap_unlockPixels(env, bmpOut);
    if (okAll) LOGI("upscale completato");
    return okAll ? JNI_TRUE : JNI_FALSE;
}

// v1.2.6: DEBLUR NAFNet, stessa dimensione. Il modello vuole RGB in [0,1]
// e restituisce [0,1] (verificato dal demo OpenCV: blobFromImage con scala
// 0.00392 e swapRB, output rimoltiplicato per 255).
// v1.2.7: il modello convertito e' STATICO (trace a tilesize + 2*prepad in
// convert_deblur.sh): OGNI tile viaggia a dimensione fissa TS x TS, anche
// quelli di bordo, riempiendo per replicazione dal buffer pad. Un tile di
// bordo piu' piccolo farebbe sbagliare i reshape interni del grafo.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_deblurBitmap(
        JNIEnv* env, jobject, jobject bmpIn, jobject bmpOut, jint tilesize, jint prepad) {
    std::lock_guard<std::mutex> runLk(g_runMutex);
    g_phase = "deblur";
    if (!g_debLoaded) {
        LOGE("modello deblur non caricato");
        return JNI_FALSE;
    }
    AndroidBitmapInfo inInfo, outInfo;
    if (AndroidBitmap_getInfo(env, bmpIn, &inInfo) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (AndroidBitmap_getInfo(env, bmpOut, &outInfo) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (inInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || outInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        LOGE("bitmap non RGBA_8888");
        return JNI_FALSE;
    }
    const int w = (int) inInfo.width;
    const int h = (int) inInfo.height;
    if ((int) outInfo.width != w || (int) outInfo.height != h) {
        LOGE("deblur: bitmap out %dx%d attesa %dx%d", (int) outInfo.width, (int) outInfo.height, w, h);
        return JNI_FALSE;
    }
    g_imgW = w;
    g_imgH = h;
    if (tilesize < 16) tilesize = 192;
    if (prepad < 0) prepad = 0;
    const int p = prepad;

    uint8_t* inPix = nullptr;
    uint8_t* outPix = nullptr;
    if (AndroidBitmap_lockPixels(env, bmpIn, (void**) &inPix) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (AndroidBitmap_lockPixels(env, bmpOut, (void**) &outPix) != ANDROID_BITMAP_RESULT_SUCCESS) {
        AndroidBitmap_unlockPixels(env, bmpIn);
        return JNI_FALSE;
    }

    // buffer RGB con bordo replicato; SLACK extra per l'arrotondamento dei
    // tile a multipli di 4 (NAFNet: unshuffle x2)
    const int SLACK = 8;
    const int PW = w + 2 * p + SLACK;
    const int PH = h + 2 * p + SLACK;
    std::vector<uint8_t> pad((size_t) PW * PH * 3);
    const uint32_t inStride = inInfo.stride;
    for (int y = 0; y < PH; y++) {
        int sy = y - p;
        if (sy < 0) sy = 0;
        if (sy > h - 1) sy = h - 1;
        const uint8_t* src = inPix + (size_t) sy * inStride;
        uint8_t* dst = pad.data() + (size_t) y * PW * 3;
        for (int x = 0; x < PW; x++) {
            int sx = x - p;
            if (sx < 0) sx = 0;
            if (sx > w - 1) sx = w - 1;
            const uint8_t* px = src + (size_t) sx * 4;
            dst[x * 3] = px[0];
            dst[x * 3 + 1] = px[1];
            dst[x * 3 + 2] = px[2];
        }
    }

    int tilesTotal = 0;
    for (int ty = 0; ty < h; ty += tilesize)
        for (int tx = 0; tx < w; tx += tilesize) tilesTotal++;
    g_tilesDone = 0;
    g_tilesTotal = tilesTotal;
    LOGI("deblur %dx%d, %d tile da %d px (prepad %d)", w, h, tilesTotal, tilesize, p);

    // v1.2.7: tile fisso TS x TS prelevato dal buffer pad con replicazione
    // dei bordi (sui tile di bordo le coordinate possono uscire dal buffer)
    const int TS = tilesize + 2 * p;
    std::vector<uint8_t> tileRGB((size_t) TS * TS * 3);
    bool okAll = true;
    for (int ty = 0; ty < h && okAll; ty += tilesize) {
        const int th = (ty + tilesize <= h) ? tilesize : (h - ty);
        for (int tx = 0; tx < w && okAll; tx += tilesize) {
            const int tw = (tx + tilesize <= w) ? tilesize : (w - tx);
            g_tileX = tx;
            g_tileY = ty;
            for (int y = 0; y < TS; y++) {
                int by = ty + y;
                if (by < 0) by = 0;
                if (by > PH - 1) by = PH - 1;
                const uint8_t* srow = pad.data() + (size_t) by * PW * 3;
                uint8_t* drow = tileRGB.data() + (size_t) y * TS * 3;
                for (int x = 0; x < TS; x++) {
                    int bx = tx + x;
                    if (bx < 0) bx = 0;
                    if (bx > PW - 1) bx = PW - 1;
                    const uint8_t* spx = srow + (size_t) bx * 3;
                    uint8_t* dpx = drow + (size_t) x * 3;
                    dpx[0] = spx[0];
                    dpx[1] = spx[1];
                    dpx[2] = spx[2];
                }
            }
            ncnn::Mat in = ncnn::Mat::from_pixels(
                tileRGB.data(), ncnn::Mat::PIXEL_RGB, TS, TS);
            // NAFNet vuole valori in [0,1]
            const float norm[3] = {1.0f / 255.0f, 1.0f / 255.0f, 1.0f / 255.0f};
            in.substract_mean_normalize(nullptr, norm);
            ncnn::Mat outm;
            {
                std::lock_guard<std::mutex> netLk(g_debMutex);
                ncnn::Extractor ex = g_debNet.create_extractor();
                bool fed = false;
                for (const char* nm : {"in0", "data", "input"}) {
                    if (ex.input(nm, in) == 0) { fed = true; break; }
                }
                if (!fed) {
                    LOGE("deblur: nessun blob di input accettato");
                    okAll = false;
                    break;
                }
                bool got = false;
                for (const char* nm : {"out0", "output"}) {
                    if (ex.extract(nm, outm) == 0) { got = true; break; }
                }
                if (!got) {
                    LOGE("deblur: nessun blob di output accettato");
                    okAll = false;
                    break;
                }
            }
            if (outm.w != TS || outm.h != TS || outm.c != 3) {
                LOGE("deblur: output inatteso %dx%dx%d (atteso %dx%dx3)", outm.w, outm.h, outm.c, TS, TS);
                okAll = false;
                break;
            }
            // centro del tile senza il prepadding, riscala [0,1] -> [0,255]
            ncnn::Mat center(tw, th, 3, (size_t) 4);
            for (int c = 0; c < 3; c++) {
                const float* srow = outm.channel(c).row(p) + (size_t) p;
                float* drow = center.channel(c).row(0);
                for (int y = 0; y < th; y++) {
                    const float* s = srow + (size_t) y * outm.w;
                    float* d = drow + (size_t) y * tw;
                    for (int x = 0; x < tw; x++) {
                        float v = s[x] * 255.0f;
                        d[x] = v < 0.0f ? 0.0f : (v > 255.0f ? 255.0f : v);
                    }
                }
            }
            std::vector<uint8_t> rgba((size_t) tw * th * 4);
            center.to_pixels(rgba.data(), ncnn::Mat::PIXEL_RGB2RGBA);
            const uint32_t outStride = outInfo.stride;
            for (int y = 0; y < th; y++) {
                memcpy(outPix + (size_t) (ty + y) * outStride + (size_t) tx * 4,
                       rgba.data() + (size_t) y * tw * 4, (size_t) tw * 4);
            }
            g_tilesDone++;
        }
    }

    AndroidBitmap_unlockPixels(env, bmpIn);
    AndroidBitmap_unlockPixels(env, bmpOut);
    if (okAll) LOGI("deblur completato");
    return okAll ? JNI_TRUE : JNI_FALSE;
}

// v1.2.6: box blur orizzontale con somma scorrevole (bordi replicati)
static void sg_blur_h(const uint8_t* src, uint8_t* dst, int w, int h, int r) {
    const int win = 2 * r + 1;
    for (int y = 0; y < h; y++) {
        const uint8_t* row = src + (size_t) y * w;
        uint8_t* out = dst + (size_t) y * w;
        int sum = 0;
        for (int x = -r; x <= r; x++) {
            int xx = x < 0 ? 0 : (x > w - 1 ? w - 1 : x);
            sum += row[xx];
        }
        for (int x = 0; x < w; x++) {
            out[x] = (uint8_t) (sum / win);
            int add = x + r + 1; if (add > w - 1) add = w - 1;
            int sub = x - r; if (sub < 0) sub = 0;
            sum += row[add] - row[sub];
        }
    }
}

// v1.2.6: box blur verticale con somma scorrevole (bordi replicati)
static void sg_blur_v(const uint8_t* src, uint8_t* dst, int w, int h, int r) {
    const int win = 2 * r + 1;
    for (int x = 0; x < w; x++) {
        int sum = 0;
        for (int y = -r; y <= r; y++) {
            int yy = y < 0 ? 0 : (y > h - 1 ? h - 1 : y);
            sum += src[(size_t) yy * w + x];
        }
        for (int y = 0; y < h; y++) {
            dst[(size_t) y * w + x] = (uint8_t) (sum / win);
            int add = y + r + 1; if (add > h - 1) add = h - 1;
            int sub = y - r; if (sub < 0) sub = 0;
            sum += src[(size_t) add * w + x] - src[(size_t) sub * w + x];
        }
    }
}

// v1.2.6: MICRO-CONTRASTO finale (la terza fase promessa della catena):
// unsharp mask a due raggi (fine raggio 2 = dettaglio, grossolano raggio 12
// = "clarity" sui solchi/tacchetti) + saturazione leggera del 8% (Ale
// diceva che i colori sembravano peggiorati: il piatto' della sfocatura si
// compensa cosi'). Lavora in-place sul bitmap 4X gia' pronto.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_microcontrastBitmap(JNIEnv* env, jobject, jobject bmp) {
    std::lock_guard<std::mutex> runLk(g_runMutex);
    g_phase = "micro-contrasto";
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bmp, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        LOGE("bitmap non RGBA_8888");
        return JNI_FALSE;
    }
    const int w = (int) info.width;
    const int h = (int) info.height;
    const uint32_t stride = info.stride;
    uint8_t* pix = nullptr;
    if (AndroidBitmap_lockPixels(env, bmp, (void**) &pix) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    const size_t n = (size_t) w * h;
    std::vector<uint8_t> orig(n), blur(n), tmp(n);
    const float AMOUNT_FINE = 0.55f;
    const float AMOUNT_COARSE = 0.18f;
    for (int c = 0; c < 3; c++) {
        // estrae il canale
        for (int y = 0; y < h; y++) {
            const uint8_t* row = pix + (size_t) y * stride;
            for (int x = 0; x < w; x++) {
                orig[(size_t) y * w + x] = row[x * 4 + c];
            }
        }
        // PASSO FINE: box blur raggio 2 per 3 volte (≈ gaussiana), poi
        // risultato = orig + AMOUNT_FINE * (orig - blur)
        const uint8_t* cur = orig.data();
        for (int pass = 0; pass < 3; pass++) {
            sg_blur_h(cur, tmp.data(), w, h, 2);
            sg_blur_v(tmp.data(), blur.data(), w, h, 2);
            cur = blur.data();
        }
        for (size_t i = 0; i < n; i++) {
            int v = orig[i] + (int) (AMOUNT_FINE * (int) (orig[i] - blur[i]));
            blur[i] = v < 0 ? 0 : (v > 255 ? 255 : (uint8_t) v);
        }
        // PASSO GROSSOLANO: box blur raggio 12 per 2 volte sul risultato
        // fine, poi risultato += AMOUNT_COARSE * (fine - coarse)
        cur = blur.data();
        for (int pass = 0; pass < 2; pass++) {
            sg_blur_h(cur, tmp.data(), w, h, 12);
            sg_blur_v(tmp.data(), orig.data(), w, h, 12);
            cur = orig.data();
        }
        for (int y = 0; y < h; y++) {
            uint8_t* row = pix + (size_t) y * stride;
            for (int x = 0; x < w; x++) {
                size_t i = (size_t) y * w + x;
                int v = blur[i] + (int) (AMOUNT_COARSE * (int) (blur[i] - orig[i]));
                row[x * 4 + c] = v < 0 ? 0 : (v > 255 ? 255 : (uint8_t) v);
            }
        }
    }
    // saturazione leggera (+8%): i colori tornano vividi dopo il deblur
    for (int y = 0; y < h; y++) {
        uint8_t* row = pix + (size_t) y * stride;
        for (int x = 0; x < w; x++) {
            int r = row[x * 4];
            int g = row[x * 4 + 1];
            int b = row[x * 4 + 2];
            int gray = (r * 30 + g * 59 + b * 11) / 100;
            int nr = gray + ((r - gray) * 108) / 100;
            int ng = gray + ((g - gray) * 108) / 100;
            int nb = gray + ((b - gray) * 108) / 100;
            row[x * 4] = nr < 0 ? 0 : (nr > 255 ? 255 : (uint8_t) nr);
            row[x * 4 + 1] = ng < 0 ? 0 : (ng > 255 ? 255 : (uint8_t) ng);
            row[x * 4 + 2] = nb < 0 ? 0 : (nb > 255 ? 255 : (uint8_t) nb);
        }
    }
    AndroidBitmap_unlockPixels(env, bmp);
    LOGI("micro-contrasto completato");
    return JNI_TRUE;
}
