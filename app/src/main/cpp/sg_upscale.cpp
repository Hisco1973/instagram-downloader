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
#include <cstdio>
#include <cstring>
#include <mutex>
#include <vector>
#include <stdarg.h>
#include <time.h>
#include <fcntl.h>
#include <setjmp.h>
#include <signal.h>
#include <unistd.h>
#include <ucontext.h>
#include <sys/syscall.h>

#define LOG_TAG "RENDI4K"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// v1.2.15 (LA RADICE del SIGSEGV della v1.2.14, letta nel sorgente ncnn
// 20250503, src/net.cpp): Net::load_param fa "if (!d->vkdev) d->vkdev =
// get_gpu_device(...)" e Net::clear() NON azzera MAI d->vkdev. La Net
// statica riusava il device Vulkan gia' FREED dalla pulizia
// (destroy_gpu_instance fa "delete g_default_vkdev[i]") = use-after-free
// al ricaricamento: SIGSEGV 2 secondi dopo "pulizia GPU dopo il deblur",
// tre volte su tre nel log di Ale (ore 02:38-02:43). FIX: come fa gia'
// il deblur, il 4x e' un PUNTATORE e OGNI caricamento usa una Net NUOVA:
// d->vkdev parte NULL e load_param si aggancia al device VERGINE
// dell'istanza Vulkan ricreata. Mai piu' stato appeso.
static ncnn::Net* g_upNet = nullptr;
static std::mutex g_netMutex;
static std::mutex g_runMutex;
static std::atomic<int> g_tilesDone{0};
static std::atomic<int> g_tilesTotal{0};
static bool g_loaded = false;

// v1.2.6: secondo modello, il deblur NAFNet.
// v1.2.10: e' un PUNTATORE: ogni tentativo di caricamento usa una Net
// NUOVA; dopo un crash quella vecchia resta leakata DI PROPOSITO e non
// viene mai piu' toccata (ripulirla potrebbe crashare di nuovo)
static ncnn::Net* g_debNet = nullptr;
static bool g_debLoaded = false;
// v1.2.10: guardia anti-crash del deblur (v1.2.9: SIGSEGV dentro ncnn al
// load del modello pnnx, fault 0x1c, tre volte su tre, l'app moriva al
// click del 4K). Caricamento e inferenza viaggiano sotto
// sigsetjmp/siglongjmp: un crash torna al wrapper, il deblur viene
// avvelenato e l'app VIVE. Continuare senza deblur lo decide Ale con un
// dialog, non noi in silenzio.
static sigjmp_buf g_debLoadJmp;
static sigjmp_buf g_debRunJmp;
static volatile sig_atomic_t g_debLoadGuard = 0;
static volatile sig_atomic_t g_debRunGuard = 0;
static volatile int g_guardTid = 0;
static bool g_debPoisoned = false;
// v1.2.16 (LA LEZIONE dei due fallimenti): ncnn cacheggia i tensori
// intermedi negli allocator BLOB A LIVELLO DEVICE, che NON si svuotano MAI
// da soli: era quello che ammazzava l'upscale dopo il deblur (v1.2.13,
// "inferenza negata" al tile 0,0). E la distruzione/ricreazione del device
// Vulkan tra le due operazioni (v1.2.14/.15) ha creato la classe di bug
// del ricaricamento (SIGSEGV della .14, "inferenza negata" al SECONDO tile
// della .15: il device ricreato non e' affidabile). SOLUZIONE DEFINITIVA:
// il device Vulkan resta VIVO per tutto il processo (come nell'era in cui
// il 4K funzionava, v1.2.5-v1.2.12) e OGNI operazione ha i SUOI allocator
// dedicati (blob + staging) che si BUTTANO insieme alla Net: la memoria
// intermedia torna al telefono senza mai toccare il device.
static ncnn::VkAllocator* g_upBlobAlloc = nullptr;
static ncnn::VkAllocator* g_upStagingAlloc = nullptr;
static ncnn::VkAllocator* g_debBlobAlloc = nullptr;
static ncnn::VkAllocator* g_debStagingAlloc = nullptr;
// v1.2.15: guardie anti-crash anche per il 4x e per la pulizia GPU (il
// crash della v1.2.14 partiva proprio dal ricaricamento dopo la pulizia):
// caricamento, inferenza e pulizia viaggiano sotto sigsetjmp/siglongjmp,
// un crash torna al wrapper e l'app VIVE col motivo chiaro nel log
static sigjmp_buf g_upLoadJmp;
static sigjmp_buf g_upRunJmp;
static sigjmp_buf g_cleanJmp;
static volatile sig_atomic_t g_upLoadGuard = 0;
static volatile sig_atomic_t g_upRunGuard = 0;
static volatile sig_atomic_t g_cleanGuard = 0;
// v1.2.10: motivo dell'ultimo fallimento del deblur, finisce nel dialog
static char g_debFail[256] = {'\0'};
// v1.2.13: motivo dell'ultimo fallimento dell'UPSCALE (stesso trucco del
// deblur): quando l'upscale muore, il log di Ale dice COSA ha risposto
// ncnn, non piu' "fallita" e basta
static char g_upFail[256] = {'\0'};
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

// v1.2.17: il file di log dell'app (quello che Ale esporta). ncnn e'
// linkata STATICA dentro questa .so: tutti i suoi NCNN_LOGE ("out of
// compute queue", "vkQueueSubmit failed -4", errori dei layer...) passano
// da __android_log_print, che qui sotto viene INTERCETTATO: le righe con
// tag ncnn (e le nostre RENDI4K) finiscono nel log dell'app con prefisso
// [NCNN]/[RENDI4K]. Fino ad oggi l'errore vero di ncnn andava solo nel
// logcat di sistema e nel log di Ale restava "inferenza negata" senza
// una cazzo di spiegazione. Basta caccia alla cieca.
static char g_ncnnLogPath[512] = {'\0'};

// dentro un signal handler niente malloc/stdio: solo syscall raw
static void sg_write_str(int fd, const char* s) {
    (void) write(fd, s, strlen(s));
}

// v1.2.17: timestamp nello STESSO formato di AppLogger ([dd/MM/yyyy
// HH:mm:ss.SSS]) cosi' il log esportato resta uniforme
static void sg_log_line(const char* scope, const char* msg) {
    if (g_ncnnLogPath[0] == '\0') return;
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    struct tm tmv;
    localtime_r(&ts.tv_sec, &tmv);
    char head[64];
    snprintf(head, sizeof(head), "[%02d/%02d/%04d %02d:%02d:%02d.%03d] [%s] ",
             tmv.tm_mday, tmv.tm_mon + 1, tmv.tm_year + 1900,
             tmv.tm_hour, tmv.tm_min, tmv.tm_sec, (int) (ts.tv_nsec / 1000000), scope);
    // niente mutex e niente RAII qui: questa funzione viene chiamata anche
    // da DENTRO le zone sorvegliate sigsetjmp (ncnn logga dentro extract):
    // un longjmp salterebbe i distruttori e ammazzerebbe il mutex per
    // sempre. open+write+close con O_APPEND: atomico quel che basta
    int fd = open(g_ncnnLogPath, O_CREAT | O_APPEND | O_WRONLY, 0644);
    if (fd < 0) return;
    sg_write_str(fd, head);
    sg_write_str(fd, msg);
    sg_write_str(fd, "\n");
    close(fd);
}

// v1.2.17: INTERCETTO __android_log_print per TUTTO cio' che gira in
// questa .so (la nostra libreria + ncnn statica). Le righe taggate ncnn e
// RENDI4K finiscono nel log dell'app, TUTTE le righe girano al logcat
// vero tramite __android_log_vprint (che NON ripassa da qui: niente
// ricorsione).
extern "C" int __android_log_print(int prio, const char* tag, const char* fmt, ...) {
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    if (tag != nullptr && (strcmp(tag, "ncnn") == 0 || strcmp(tag, "RENDI4K") == 0)) {
        sg_log_line(tag, buf);
    }
    va_start(ap, fmt);
    int r = __android_log_vprint(prio, tag, fmt, ap);
    va_end(ap);
    return r < 0 ? n : r;
}

// dentro un signal handler niente malloc/stdio: solo syscall raw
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
    // v1.2.10: crash dentro una zona sorvegliata del deblur? si torna al
    // wrapper (SOLO se il crash e' nello stesso thread della guardia: un
    // longjmp dal thread sbagliato e' un disastro)
    // v1.2.15: zone sorvegliate anche per 4x e pulizia GPU
    if ((g_debLoadGuard || g_debRunGuard || g_upLoadGuard || g_upRunGuard || g_cleanGuard) && (int) syscall(SYS_gettid) == g_guardTid) {
        if (g_debLoadGuard) {
            g_debLoadGuard = 0;
            siglongjmp(g_debLoadJmp, 1);
        }
        if (g_debRunGuard) {
            g_debRunGuard = 0;
            siglongjmp(g_debRunJmp, 1);
        }
        if (g_upLoadGuard) {
            g_upLoadGuard = 0;
            siglongjmp(g_upLoadJmp, 1);
        }
        if (g_upRunGuard) {
            g_upRunGuard = 0;
            siglongjmp(g_upRunJmp, 1);
        }
        g_cleanGuard = 0;
        siglongjmp(g_cleanJmp, 1);
    }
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

// v1.2.17: il path del log dell'app per l'intercettore dei log di ncnn
extern "C" JNIEXPORT void JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_nativeSetNcnnLogPath(JNIEnv* env, jobject, jstring jPath) {
    const char* p = env->GetStringUTFChars(jPath, nullptr);
    if (p) {
        strncpy(g_ncnnLogPath, p, sizeof(g_ncnnLogPath) - 1);
        g_ncnnLogPath[sizeof(g_ncnnLogPath) - 1] = '\0';
        env->ReleaseStringUTFChars(jPath, p);
    }
}

// v1.2.17: libera SOLO il deblur (pesi + allocator dedicati) senza toccare
// il device Vulkan e senza toccare il 4x: serve per il "Solo 4K" di Ale,
// che cosi' gira con la GPU tutta per se' come nell'era v1.2.5-v1.2.12
extern "C" JNIEXPORT void JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_nativeFreeDeblur(JNIEnv*, jobject) {
    g_netMutex.lock();
    if (g_debPoisoned) {
        // avvelenato: si buttano solo i puntatori (leak di proposito)
        g_debNet = nullptr;
        g_debBlobAlloc = nullptr;
        g_debStagingAlloc = nullptr;
        g_debLoaded = false;
    } else {
        delete g_debNet;
        g_debNet = nullptr;
        delete g_debBlobAlloc;
        g_debBlobAlloc = nullptr;
        delete g_debStagingAlloc;
        g_debStagingAlloc = nullptr;
        g_debLoaded = false;
    }
    g_netMutex.unlock();
    LOGI("deblur liberato su richiesta (pesi e allocator restituiti, device caldo)");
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
    // v1.2.15: il mutex si prende e si molla A MANO (niente lock_guard):
    // la guardia anti-crash salta i distruttori e un RAII qui lascerebbe
    // il mutex morto per sempre (lezione v1.2.10). Ogni via d'uscita
    // rilascia a mano.
    g_netMutex.lock();
    if (g_loaded) { g_netMutex.unlock(); return JNI_TRUE; }
    g_phase = "load 4x";
    if (sigsetjmp(g_upLoadJmp, 1) == 0) {
        g_guardTid = (int) syscall(SYS_gettid);
        g_upLoadGuard = 1;
        const char* p = env->GetStringUTFChars(jParam, nullptr);
        const char* b = env->GetStringUTFChars(jBin, nullptr);
        // v1.2.15: Net NUOVA a OGNI caricamento (vedi commento su g_upNet):
        // e' il fix del SIGSEGV della v1.2.14, la Net vecchia riusava il
        // device Vulkan freed dalla pulizia. La Net nuova ha d->vkdev NULL
        // e load_param si aggancia al device VERGINE dell'istanza ricreata.
        ncnn::Net* net = new ncnn::Net();
        net->opt.use_vulkan_compute = true;
        // v1.2.12 (richiesta di Ale: la pelle nel 4K veniva gialla e anemica):
        // anche l'fp16 storage ricomponeva i pesi sulla GPU, stessa famiglia del
        // bug int8 della v1.2.7. L'upscale gira in fp32: vulkan resta per la
        // velocita', i pesi restano interi, i colori restano quelli della foto
        net->opt.use_fp16_packed = false;
        net->opt.use_fp16_storage = false;
        net->opt.use_fp16_arithmetic = false;
        net->opt.use_int8_storage = false;   // v1.2.7: int8 storage ricomponeva i pesi a 8 bit = colori sfasati
        net->opt.use_int8_arithmetic = false;
        // v1.2.16: allocator DEDICATI del 4x (niente piu' cache condivisa a
        // livello device): si buttano insieme alla Net in cleanupGpu
        ncnn::VkAllocator* blobAlloc = nullptr;
        ncnn::VkAllocator* stagingAlloc = nullptr;
        ncnn::VulkanDevice* vkdev = ncnn::get_gpu_device(ncnn::get_default_gpu_index());
        if (vkdev != nullptr) {
            blobAlloc = new ncnn::VkBlobAllocator(vkdev);
            stagingAlloc = new ncnn::VkStagingAllocator(vkdev);
            net->opt.blob_vkallocator = blobAlloc;
            net->opt.workspace_vkallocator = blobAlloc;
            net->opt.staging_vkallocator = stagingAlloc;
        }
        int rcParam = net->load_param(p);
        int rcModel = (rcParam == 0) ? net->load_model(b) : -1;
        bool ok = (rcParam == 0 && rcModel == 0);
        env->ReleaseStringUTFChars(jParam, p);
        env->ReleaseStringUTFChars(jBin, b);
        if (ok) {
            // la Net vecchia si butta SOLO adesso che la nuova e' gia'
            // caricata e valida; PRIMA la Net, POI i suoi allocator
            delete g_upNet;
            g_upNet = net;
            delete g_upBlobAlloc;
            g_upBlobAlloc = blobAlloc;
            delete g_upStagingAlloc;
            g_upStagingAlloc = stagingAlloc;
        } else {
            delete net;
            delete blobAlloc;
            delete stagingAlloc;
            // v1.2.17: il codice ESATTO del rifiuto finisce nel log
            LOGE("loadModel rifiutato: load_param=%d load_model=%d", rcParam, rcModel);
        }
        g_upLoadGuard = 0;
        g_loaded = ok;
        g_netMutex.unlock();
        if (ok) LOGI("modello 4x-UltraSharp caricato (vulkan, Net nuova)");
        else {
            LOGE("loadModel fallito");
            // v1.2.13: il motivo finisce nel log di Ale (stesso trucco del deblur)
            snprintf(g_upFail, sizeof(g_upFail),
                     "caricamento del modello 4x rifiutato da ncnn (memoria Vulkan esaurita?)");
        }
        return ok ? JNI_TRUE : JNI_FALSE;
    }
    // crash di ncnn durante il caricamento del 4x: l'app VIVE, il 4K
    // fallisce col motivo chiaro invece di ammazzare il telefono
    g_upLoadGuard = 0;
    // la Net nuova e' morta a meta': non si tocca mai piu' (leak di proposito)
    g_upNet = nullptr;
    g_netMutex.unlock();
    LOGE("loadModel: CRASH di ncnn durante il caricamento del 4x, catturato dalla guardia");
    snprintf(g_upFail, sizeof(g_upFail), "crash di ncnn durante il caricamento del modello 4x");
    return JNI_FALSE;
}

// v1.2.10: carica il modello deblur NAFNet convertito da pnnx. Il modello
// della v1.2.9 faceva SIGSEGV dentro ncnn al load (fault 0x1c) e l'app
// moriva appena Ale toccava "Rendi 4K": nessuno aveva mai aperto quel file
// con una ncnn prima di lui. Ora ogni tentativo viaggia sotto la guardia
// anti-crash e con configurazioni progressive (vulkan+fp16, vulkan+fp32,
// cpu): se una configurazione avvelena ncnn si passa alla prossima. Se
// TUTTE falliscono il deblur e' "morto": il motivo finisce nel dialog di
// Ale (deblurFailReason) e la catena continua SOLO se lui vuole. Niente
// mutex qui: la guardia salta i distruttori e il 4K e' single-flight.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_loadDeblur(JNIEnv* env, jobject, jstring jParam, jstring jBin) {
    if (g_debLoaded) return JNI_TRUE;
    if (g_debPoisoned) {
        LOGE("deblur gia' avvelenato in questo processo: niente secondo tentativo");
        return JNI_FALSE;
    }
    const char* p = env->GetStringUTFChars(jParam, nullptr);
    const char* b = env->GetStringUTFChars(jBin, nullptr);
    // v1.2.12 (fix del log di Capodanno): il deblur caricato in
    // vulkan+fp16 AVVELENAVA il contesto Vulkan per l'upscale fp32: il
    // deblur finiva (47 s), l'upscale moriva 4 secondi dopo e da li' in
    // poi TUTTO il nativo falliva all'istante fino al riavvio (device
    // perso). Stessa famiglia del bug int8 della v1.2.7: MAI mischiare
    // precisioni diverse sullo stesso contesto Vulkan. Ora il deblur gira
    // con gli STESSI flag dell'upscale (vulkan, TUTTO fp32, anche il
    // packed), e il cpu e' l'ultima spiaggia. Niente piu' fp16 da nessuna
    // parte, nemmeno nel packed (prima era legato a vulkan).
    struct Cfg { bool vulkan; const char* name; };
    const Cfg cfgs[2] = {
        { true,  "vulkan+fp32" },
        { false, "cpu" },
    };
    bool ok = false;
    for (int i = 0; i < 2 && !ok; i++) {
        g_phase = "load deblur";
        LOGI("deblur: provo il caricamento %s", cfgs[i].name);
        snprintf(g_debFail, sizeof(g_debFail), "caricamento %s non riuscito", cfgs[i].name);
        ncnn::Net* net = new ncnn::Net();
        net->opt.use_vulkan_compute = cfgs[i].vulkan;
        net->opt.use_fp16_packed = false;   // v1.2.12: mai fp16, nemmeno packed
        net->opt.use_fp16_storage = false;
        net->opt.use_fp16_arithmetic = false;
        net->opt.use_int8_storage = false;   // v1.2.7: int8 storage = colori sfasati
        net->opt.use_int8_arithmetic = false;
        // v1.2.16: allocator DEDICATI anche per il deblur: i suoi tensori
        // intermedi (centinaia di MB) si buttano con l'allocator DOPO la
        // corsa, invece di restare appesi nella cache del device
        ncnn::VkAllocator* blobAlloc = nullptr;
        ncnn::VkAllocator* stagingAlloc = nullptr;
        if (cfgs[i].vulkan) {
            ncnn::VulkanDevice* vkdev = ncnn::get_gpu_device(ncnn::get_default_gpu_index());
            if (vkdev != nullptr) {
                blobAlloc = new ncnn::VkBlobAllocator(vkdev);
                stagingAlloc = new ncnn::VkStagingAllocator(vkdev);
                net->opt.blob_vkallocator = blobAlloc;
                net->opt.workspace_vkallocator = blobAlloc;
                net->opt.staging_vkallocator = stagingAlloc;
            }
        }
        g_guardTid = (int) syscall(SYS_gettid);
        if (sigsetjmp(g_debLoadJmp, 1) == 0) {
            g_debLoadGuard = 1;
            bool loaded = net->load_param(p) == 0 && net->load_model(b) == 0;
            g_debLoadGuard = 0;
            if (loaded) {
                delete g_debNet;
                g_debNet = net;
                delete g_debBlobAlloc;
                g_debBlobAlloc = blobAlloc;
                delete g_debStagingAlloc;
                g_debStagingAlloc = stagingAlloc;
                g_debLoaded = true;
                g_debFail[0] = '\0';
                ok = true;
                LOGI("modello deblur NAFNet caricato (%s)", cfgs[i].name);
            } else {
                LOGE("deblur: caricamento %s rifiutato da ncnn", cfgs[i].name);
                int shown = 0;
                for (const auto& blob : net->blobs()) {
                    if (shown++ >= 10) break;
                    LOGE("  blob: %s", blob.name.c_str());
                }
                delete net;
                delete blobAlloc;
                delete stagingAlloc;
            }
        } else {
            // crash dentro ncnn catturato dalla guardia: la Net avvelenata
            // resta leakata DI PROPOSITO (toccarla di nuovo e' rischioso)
            g_debLoadGuard = 0;
            snprintf(g_debFail, sizeof(g_debFail), "crash di ncnn durante il caricamento %s", cfgs[i].name);
            LOGE("deblur: CRASH durante il caricamento %s, passo alla prossima configurazione", cfgs[i].name);
        }
    }
    env->ReleaseStringUTFChars(jParam, p);
    env->ReleaseStringUTFChars(jBin, b);
    if (!ok) {
        g_debPoisoned = true;
        LOGE("deblur non caricabile in nessuna configurazione: %s", g_debFail);
    }
    return ok ? JNI_TRUE : JNI_FALSE;
}

// v1.2.10: il motivo per cui il deblur e' morto, finisce nel dialog di Ale
extern "C" JNIEXPORT jstring JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_nativeDeblurFailReason(JNIEnv* env, jobject) {
    return env->NewStringUTF(g_debFail[0] != '\0' ? g_debFail : "motivo sconosciuto");
}

// v1.2.13: il motivo per cui l'UPSCALE e' morto, finisce nel log e nel
// messaggio di Ale (stesso trucco del deblur)
extern "C" JNIEXPORT jstring JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_nativeUpscaleFailReason(JNIEnv* env, jobject) {
    return env->NewStringUTF(g_upFail[0] != '\0' ? g_upFail : "motivo sconosciuto");
}

// v1.2.12 (fix del log di Capodanno: "dalla seconda volta dice pronto ma
// poi si blocca"): dopo un fallimento del deblur il nativo continuava a
// dire "gia' caricato" (g_debLoaded=true) e il dialog "Deblur pronto"
// era una BUGIA: il motore era morto dentro. Ora il Kotlin, quando cancella
// i file del modello, chiama ANCHE questa: la prossima richiesta ricarica
// DAVVERO. La Net vecchia resta leakata DI PROPOSITO come dopo un crash
// (toccarla e' rischioso). Il flag "avvelenato" da crash NON si tocca:
// dopo un crash vero non si riprova finche' l'app non riparte.
extern "C" JNIEXPORT void JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_nativeInvalidateDeblur(JNIEnv*, jobject) {
    g_debLoaded = false;
    g_debNet = nullptr;   // leak deliberato: la Net morta non si tocca
    LOGI("deblur: stato in memoria invalidato, alla prossima si ricarica davvero");
}

// v1.2.12: stesso trattamento per il modello 4x dopo un fallimento
// dell'upscale: alla prossima richiesta si ricarica invece di fallire
// all'istante per sempre (nel log di Capodanno tutto il nativo moriva in
// 20 ms dopo il primo fallimento)
extern "C" JNIEXPORT void JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_nativeInvalidateModel(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lk(g_netMutex);
    g_loaded = false;   // la prossima loadModel ricarica dentro la stessa Net
    LOGI("4k: stato in memoria invalidato, alla prossima si ricarica davvero");
}

// v1.2.14 (ordine di Ale, 01/01/2027: "ad ogni operazione PULISCE tutto
// quello che mette in memoria, riuscita o fallita"): PULIZIA TOTALE.
// La corsa del deblur lascia nella CACHE dei blob allocator di ncnn
// centinaia di MB di tensori intermedi fp32 che ncnn NON restituisce MAI
// a Vulkan: era questo che faceva morire l'upscale al primo tile
// ("inferenza negata", log di Ale ore 01:42, build 92) e rifiutare ogni
// loadModel successivo. Qui si butta TUTTO: le due Net, il device Vulkan
// intero e le sue cache; la prossima operazione riparte con un device
// VERGINE. Costa 2-3 secondi di ricarica del modello: prezzo giusto,
// la memoria torna al telefono per le altre operazioni e le altre app.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_nativeCleanupGpu(JNIEnv*, jobject) {
    // v1.2.15: mutex A MANO e guardia anti-crash anche qui. Il longjmp salta
    // i distruttori: niente lock_guard, si rilascia a mano.
    // v1.2.16: NON SI DISTRUGGE PIU' IL DEVICE VULKAN. Con gli allocator
    // dedicati per ogni operazione, buttare le Net + i loro allocator
    // restituisce TUTTA la memoria (pesi + tensori intermedi) senza mai
    // ricreare il device: la ricreazione era la fabbrica di guasti
    // (SIGSEGV della v1.2.14, "inferenza negata" al secondo tile della
    // v1.2.15). Il device resta caldo per l'operazione dopo.
    g_netMutex.lock();
    g_phase = "pulizia GPU";
    if (sigsetjmp(g_cleanJmp, 1) == 0) {
        g_guardTid = (int) syscall(SYS_gettid);
        g_cleanGuard = 1;
        // il deblur avvelenato da un crash NON si tocca (leak di proposito):
        // si butta solo il puntatore, la Net morta non si distrugge mai
        if (g_debNet != nullptr && !g_debPoisoned) {
            delete g_debNet;
        }
        g_debNet = nullptr;
        g_debLoaded = false;
        if (!g_debPoisoned) {
            delete g_debBlobAlloc;
            delete g_debStagingAlloc;
        }
        g_debBlobAlloc = nullptr;
        g_debStagingAlloc = nullptr;
        delete g_upNet;
        g_upNet = nullptr;
        delete g_upBlobAlloc;
        g_upBlobAlloc = nullptr;
        delete g_upStagingAlloc;
        g_upStagingAlloc = nullptr;
        g_loaded = false;
        g_cleanGuard = 0;
        g_netMutex.unlock();
        LOGI("pulizia GPU: Net e allocator buttati, memoria restituita al telefono (device Vulkan caldo per la prossima)");
        return JNI_TRUE;
    }
    // crash durante la pulizia: l'app VIVE. Le Net possono essere a meta'
    // distruzione: si buttano i PUNTATORI SENZA delete (leak di proposito,
    // come il deblur avvelenato) per non toccare mai piu' memoria mezza
    // morta. Il 4x si ricarica dal pacchetto alla prossima richiesta.
    g_cleanGuard = 0;
    g_debNet = nullptr;
    g_debBlobAlloc = nullptr;
    g_debStagingAlloc = nullptr;
    g_upNet = nullptr;
    g_upBlobAlloc = nullptr;
    g_upStagingAlloc = nullptr;
    g_debLoaded = false;
    g_loaded = false;
    g_netMutex.unlock();
    LOGE("pulizia GPU: crash catturato, memoria leakata di proposito, l'app vive");
    return JNI_FALSE;
}

// v1.2.15: l'inferenza del 4x e' una funzione INNER (stesso schema del
// deblur): il wrapper Java_..._upscaleBitmap qui sotto la gira sotto la
// guardia anti-crash col mutex preso a mano
static jboolean upscaleBitmapInner(JNIEnv* env, jobject bmpIn, jobject bmpOut, jint tilesize, jint prepad) {
    g_phase = "upscale";
    if (!g_loaded) {
        LOGE("modello non caricato");
        snprintf(g_upFail, sizeof(g_upFail), "il modello 4x non e' caricato");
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
                // v1.2.15: g_upNet e' un PUNTATORE (Net nuova a ogni load):
                // doppio check col g_loaded sopra, niente mutex per tile
                // (il deblur non lo fa e il 4K e' single-flight)
                if (g_upNet == nullptr) {
                    LOGE("Net 4x vuota al tile %d,%d", tx, ty);
                    snprintf(g_upFail, sizeof(g_upFail),
                             "la Net del 4x e' stata buttata a meta' lavoro");
                    okAll = false;
                    break;
                }
                ncnn::Extractor ex = g_upNet->create_extractor();
                // v1.2.13: il motivo ESATTO (input rifiutato o inferenza
                // negata) finisce nel log di Ale: il "4K fallito" del
                // log di Capodanno non diceva UN CAZZO su cosa fosse
                // successo dentro ncnn
                int inRc = ex.input("data", in);
                int exRc = (inRc == 0) ? ex.extract("output", outm) : -1;
                if (inRc != 0 || exRc != 0) {
                    // v1.2.16: il CODICE di ritorno esatto di ncnn finisce
                    // nel log di Ale: -100 = allocazione Vulkan fallita,
                    // -1 = blob mancante, numeri piccoli negativi = VkResult
                    // del driver (-2 = memoria esaurita, -4 = device perso).
                    // Col log di prima ("inferenza negata" senza codice) era
                    // caccia alla cieca
                    LOGE("extract fallito al tile %d,%d: inRc=%d exRc=%d", tx, ty, inRc, exRc);
                    snprintf(g_upFail, sizeof(g_upFail),
                             "inferenza Vulkan del tile %d,%d fallita (%s, rc=%d): ncnn non e' riuscito a calcolare il pezzo di foto",
                             tx, ty, (inRc != 0) ? "input rifiutato dal modello" : "inferenza negata", exRc);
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

// v1.2.15: wrapper con guardia anti-crash attorno ALLA inferenza del 4x
// (stesso schema del deblur v1.2.10). Un crash qui dentro (Vulkan storto,
// tile pazzo) non ammazza piu' l'app: si torna col motivo chiaro nel log
// e il 4K fallisce PULITO. Il mutex si prende e si molla A MANO perche'
// il longjmp salta i distruttori (il rilascio e' legale: stesso thread).
extern "C" JNIEXPORT jboolean JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_upscaleBitmap(
        JNIEnv* env, jobject, jobject bmpIn, jobject bmpOut, jint tilesize, jint prepad) {
    // v1.2.12 (fix freeze di Ale): mai aspettare il mutex all'infinito: se
    // c'e' un 4K zombia nel processo si esce subito (vedi deblurBitmap).
    // Il try_lock PRENDE il mutex: le vie d'uscita lo rilasciano a mano.
    if (!g_runMutex.try_lock()) {
        LOGE("upscale: un altro lavoro 4K tiene il mutex, esco senza aspettare");
        snprintf(g_upFail, sizeof(g_upFail),
                 "un altro 4K e' ancora in corso nel processo (chiudi e riapri l'app se si e' bloccato)");
        return JNI_FALSE;
    }
    if (sigsetjmp(g_upRunJmp, 1) == 0) {
        g_guardTid = (int) syscall(SYS_gettid);
        g_upRunGuard = 1;
        jboolean r = upscaleBitmapInner(env, bmpIn, bmpOut, tilesize, prepad);
        g_upRunGuard = 0;
        g_runMutex.unlock();
        return r;
    }
    // crash di ncnn durante l'upscale: l'app VIVE, il motivo finisce nel log
    g_upRunGuard = 0;
    g_runMutex.unlock();
    snprintf(g_upFail, sizeof(g_upFail), "crash di ncnn durante l'upscale (tile %d,%d)", g_tileX, g_tileY);
    LOGE("upscale: CRASH durante l'inferenza, catturato dalla guardia, l'app vive");
    return JNI_FALSE;
}

// v1.2.6: DEBLUR NAFNet, stessa dimensione. Il modello vuole RGB in [0,1]
// e restituisce [0,1] (verificato dal demo OpenCV: blobFromImage con scala
// 0.00392 e swapRB, output rimoltiplicato per 255).
// v1.2.7: il modello convertito e' STATICO (trace a tilesize + 2*prepad in
// convert_deblur.sh): OGNI tile viaggia a dimensione fissa TS x TS, anche
// quelli di bordo, riempiendo per replicazione dal buffer pad. Un tile di
// bordo piu' piccolo farebbe sbagliare i reshape interni del grafo.
static jboolean deblurBitmapInner(JNIEnv* env, jobject bmpIn, jobject bmpOut, jint tilesize, jint prepad);

// v1.2.10: wrapper con la guardia anti-crash attorno ALLA inferenza del
// deblur: un crash qui (per esempio dentro Vulkan) non ammazza piu' l'app,
// il deblur viene avvelenato e la catena prosegue SOLO se Ale lo dice.
// Il mutex si prende e si rilascia A MANO perche' il longjmp salta i
// distruttori (il rilascio e' legale: siamo nello stesso thread)
extern "C" JNIEXPORT jboolean JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_deblurBitmap(
        JNIEnv* env, jobject, jobject bmpIn, jobject bmpOut, jint tilesize, jint prepad) {
    // v1.2.12 (fix freeze di Ale: "dice pronto ma poi si blocca e non fa
    // un cazzo"): se il mutex e' gia' preso c'e' un 4K ZOMBIA nel processo
    // (una catena cancellata a meta' col viewer chiuso: il JNI non muore
    // con la coroutine e continua a tenere il mutex). Prima qui si
    // aspettava IN ETERNO. Ora si esce subito col motivo chiaro.
    // NOTA: il try_lock qui sotto PRENDE il mutex: le vie d'uscita del
    // wrapper lo rilasciano a mano come prima.
    if (!g_runMutex.try_lock()) {
        snprintf(g_debFail, sizeof(g_debFail),
                 "un altro 4K e' ancora in corso nel processo (chiudi e riapri l'app se si e' bloccato)");
        LOGE("deblur: un altro lavoro 4K tiene il mutex, esco senza aspettare");
        return JNI_FALSE;
    }
    if (sigsetjmp(g_debRunJmp, 1) == 0) {
        g_guardTid = (int) syscall(SYS_gettid);
        g_debRunGuard = 1;
        jboolean r = deblurBitmapInner(env, bmpIn, bmpOut, tilesize, prepad);
        // v1.2.12 (fix "motivo sconosciuto" del log di Capodanno): anche
        // un fallimento PULITO (inferenza negata, tile morto) ora dice il
        // suo motivo nel dialog di Ale, non piu' "sconosciuto"
        if (r == JNI_FALSE && g_debFail[0] == '\0') {
            snprintf(g_debFail, sizeof(g_debFail),
                     "l'inferenza non e' riuscita (vedi logcat: contesto Vulkan?)");
        }
        // v1.2.13 (fix del log di Capodanno, LA RADICE del "4K fallito
        // subito dopo il deblur"): il deblur ha finito e il suo risultato
        // e' gia' TUTTO scritto nel bitmap di uscita: i suoi ~120 MB di
        // PESI si liberano dalla GPU ADESSO, prima che l'upscale vada in
        // inferenza. Era questo che ammazzava l'upscale a 2,5 secondi
        // dalla fine del deblur (v1.2.11 e v1.2.12, stesso sintomo): due
        // reti giganti sulla stessa GPU e l'upscale partiva con la
        // memoria Vulkan allo stremo. TUTTO RESTA SU GPU: stessa
        // velocita', stessa qualita', zero compromessi; se il deblur
        // serve ancora (ripasso, prossima foto) loadDeblur lo ricarica
        // in pochi secondi. Il delete sta DENTRO la guardia anti-crash:
        // se mai dovesse crepare, la guardia lo cattura come per l'inferenza.
        if (r == JNI_TRUE) {
            delete g_debNet;
            g_debNet = nullptr;
            g_debLoaded = false;
            // v1.2.16: si buttano anche gli allocator DEDICATI del deblur:
            // e' QUI che i tensori intermedi (centinaia di MB nella cache
            // blob) tornano al telefono, PRIMA che l'upscale parta. Il
            // device Vulkan NON si tocca: resta caldo, l'upscale lo usa
            // subito senza ricreare niente (era il giro vizioso della
            // v1.2.14/.15: distruggere e ricreare il device creava piu'
            // casini di quanti ne risolvesse)
            delete g_debBlobAlloc;
            g_debBlobAlloc = nullptr;
            delete g_debStagingAlloc;
            g_debStagingAlloc = nullptr;
            LOGI("deblur: pesi e allocator liberati dalla GPU prima dell'upscale (memoria intermedia restituita)");
        } else {
            // v1.2.17: fallimento PULITO (niente crash): anche qui si
            // liberano pesi e allocator del deblur, cosi' l'upscale che
            // viene dopo (se Ale dice di continuare) non trova i suoi
            // tensori intermedi ancora appesi nella cache
            delete g_debNet;
            g_debNet = nullptr;
            delete g_debBlobAlloc;
            g_debBlobAlloc = nullptr;
            delete g_debStagingAlloc;
            g_debStagingAlloc = nullptr;
            g_debLoaded = false;
            LOGI("deblur fallito: pesi e allocator liberati comunque prima dell'upscale");
        }
        g_debRunGuard = 0;
        g_runMutex.unlock();
        return r;
    }
    g_debRunGuard = 0;
    g_runMutex.unlock();
    g_debPoisoned = true;
    snprintf(g_debFail, sizeof(g_debFail), "crash di ncnn durante il deblur della foto");
    LOGE("deblur: CRASH durante l'inferenza, deblur disattivato per questa sessione");
    return JNI_FALSE;
}

static jboolean deblurBitmapInner(JNIEnv* env, jobject bmpIn, jobject bmpOut, jint tilesize, jint prepad) {
    g_phase = "deblur";
    if (!g_debLoaded || g_debNet == nullptr) {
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
                // v1.2.10: niente lock qui: la guardia anti-crash salta i
                // distruttori e un mutex morto a meta' inferenza resterebbe
                // bloccato per sempre (il 4K e' single-flight per design)
                ncnn::Extractor ex = g_debNet->create_extractor();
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
    // v1.2.12 (fix freeze di Ale): mai aspettare il mutex all'infinito
    // (vedi deblurBitmap): un 4K zombia nel processo non deve congelare
    // anche questa fase
    if (!g_runMutex.try_lock()) {
        LOGE("micro-contrasto: un altro lavoro 4K tiene il mutex, esco senza aspettare");
        return JNI_FALSE;
    }
    g_runMutex.unlock();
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
