/*
 * v1.2.0 SocialGrab: motore nativo "Rendi 4K".
 * Upscale 4x di una foto AndroidBitmap con la rete ESRGAN 4x-UltraSharp
 * (ncnn, compute Vulkan), a tile con prepadding replicato ai bordi.
 * JNI per com.socialgrab.app.upscale.UpscaleNative.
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
            sg_write_str(fd, ") nel motore 4K durante il tile x=");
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
    g_net.opt.use_int8_storage = true;
    g_net.opt.use_int8_arithmetic = false;
    bool ok = g_net.load_param(p) == 0 && g_net.load_model(b) == 0;
    env->ReleaseStringUTFChars(jParam, p);
    env->ReleaseStringUTFChars(jBin, b);
    g_loaded = ok;
    if (ok) LOGI("modello 4x-UltraSharp caricato (vulkan)");
    else LOGE("loadModel fallito");
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_upscaleBitmap(
        JNIEnv* env, jobject, jobject bmpIn, jobject bmpOut, jint tilesize, jint prepad) {
    std::lock_guard<std::mutex> runLk(g_runMutex);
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
