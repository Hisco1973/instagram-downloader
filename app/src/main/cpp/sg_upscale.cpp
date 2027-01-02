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
 * - micro-contrasto finale: unsharp mask a due raggi (v1.2.23: senza saturazione)
 *
 * v1.2.19 (LA RADICE FINALE della saga 4K, dai log di Ale dell'01/01 ore
 * 03:29/03:32/11:00): dopo UNA inferenza NAFNet nel processo, la prima
 * inferenza del 4x muore SEMPRE, in OGNI topologia provata da v1.2.11 a
 * v1.2.17 (niente free, free dei pesi, device distrutto e ricreato,
 * pulizia totale + ricarica, free solo del deblur: vkQueueSubmit -4).
 * Il veleno sopravvive pure alla ricreazione del device Vulkan: sta nel
 * processo/driver, non negli oggetti ncnn. L'unica topologia che ha MAI
 * funzionato: il 4x SOLO in un processo che non ha mai visto NAFNet.
 * FIX: il deblur gira in un PROCESSO FIGLIO isolato (fork all'avvio,
 * prima che il padre tocchi Vulkan). Il figlio ha il suo Vulkan, il
 * padre non esegue MAI NAFNet e il suo device resta vergine per il 4x.
 */
#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <ncnn/net.h>
#include <ncnn/gpu.h>
#include <ncnn/mat.h>
#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <mutex>
#include <vector>
#include <stdarg.h>
#include <time.h>
#include <fcntl.h>
#include <poll.h>
#include <dlfcn.h>
#include <setjmp.h>
#include <signal.h>
#include <unistd.h>
#include <ucontext.h>
#include <sys/syscall.h>
#include <sys/mman.h>
#include <sys/wait.h>
#include <errno.h>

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
// v1.2.19: le guardie sigsetjmp del deblur NON servono piu': il deblur
// gira in un processo figlio isolato, un suo crash ammazza solo il
// figlio e il padre lo racconta nel log. Le guardie restano per il 4x
// e per la pulizia GPU, che continuano a girare nel padre.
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
// v1.2.21: rc dell'ULTIMA inferenza 4x fallita nel processo figlio. Serve
// alla DIAGNOSI della cascata: -4 = VK_ERROR_DEVICE_LOST (il driver resetta
// la GPU sotto il carico di quella config), -2/-100 = memoria esaurita.
static int g_upLastRc = 0;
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
    if ((g_upLoadGuard || g_upRunGuard || g_cleanGuard) && (int) syscall(SYS_gettid) == g_guardTid) {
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

// v1.2.19: IL PROCESSO FIGLIO DEL DEBLUR. Arena in memoria condivisa
// (mmap MAP_SHARED ereditata dal figlio col fork): il padre ci scrive la
// foto e i parametri del job, il figlio ci scrive il risultato e il suo
// heartbeat. La pipe fa da campanello: il figlio dorme su read() a costo
// zero finche' non arriva un byte.
struct SgDeblurArena {
    volatile uint32_t magic;        // SG_DB_MAGIC quando l'arena e' valida
    volatile uint32_t status;       // 0 idle, 1 job pronto, 2 in corso, 3 ok, 4 fallito
    volatile uint32_t jobSeq;       // numero del job, per non leggere status vecchi
    volatile uint32_t w, h, tilesize, prepad;
    volatile uint32_t heartbeat;    // tile fatti dal figlio (specchiati da progress())
    volatile uint64_t heartbeatMs;  // ultimo segno di vita (CLOCK_MONOTONIC in ms)
    // v1.2.23 (bug del 400% di Ale): il figlio scrive qui QUANTI tile ha
    // la config che gira ADESSO. Il padre contava i tile col size della
    // PRIMA config (128): 221 fatti su 63 totali = 351%, e Ale ha visto
    // pure il 400. Ora il padre rilegge questo totale a ogni polling e la
    // percentuale e' VERA, riparte da 0 a ogni config della cascata.
    volatile uint32_t heartbeatTot;  // tile TOTALI della config in corso (li scrive il figlio)
    char paramPath[512];
    char binPath[512];
    char logPath[512];
    char crashPath[512];
    char reason[256];               // motivo del fallimento, in italiano
    char cfgName[96];                // v1.2.23: config Vulkan in corso (la UI la mostra)
    // v1.2.20: il processo isolato fa ANCHE l'upscale 4x. Il risultato 4x
    // (fino a 256 MB RGBA) non sta nell'arena da 24 MB: il figlio lo
    // scrive su un FILE (outPath) e il padre lo rilegge.
    char upParamPath[512];
    char upBinPath[512];
    char outPath[512];
    volatile uint32_t mode;         // 1 = deblur (come sempre), 2 = upscale 4x
    volatile uint32_t outW, outH;  // dimensioni del file risultato (4x)
};
#define SG_DB_MAGIC   0x53444252u
// input e output RGBA dell'arena: fino a 6 MP ciascuno (il Rendi 4K
// accetta foto fino a 4 MP, quindi abbondante)
#define SG_DB_IN_BYTES  (24u * 1024u * 1024u)
#define SG_DB_OUT_BYTES (24u * 1024u * 1024u)
static SgDeblurArena* g_dbArena = nullptr;
static uint8_t* g_dbArenaIn = nullptr;
static uint8_t* g_dbArenaOut = nullptr;
static pid_t g_dbSrvPid = 0;
static int g_dbSrvFd = -1;             // lato scrittura del campanello (padre)
static bool g_dbSrvReady = false;
static bool g_dbAmChild = false;       // true SOLO nella copia del figlio dopo il fork
// v1.2.19: true se il processo PADRE ha gia' inizializzato Vulkan (vulkanOk
// o loadModel): a quel punto un fork erediterebbe handle Vulkan NON validi
// nel figlio, quindi il server non si puo' piu' creare in questa sessione.
static bool g_parentVulkanTouched = false;
static char g_debParamPath[512] = {'\0'};
static char g_debBinPath[512] = {'\0'};
// v1.2.20: path del modello 4x, passati al figlio per l'upscale isolato
static char g_upParamPath[512] = {'\0'};
static char g_upBinPath[512] = {'\0'};

static uint64_t sg_monotonic_ms() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t) ts.tv_sec * 1000ull + (uint64_t) ts.tv_nsec / 1000000ull;
}

static bool sg_deblur_load(const char* param, const char* bin);
static bool sg_deblur_load_cfg(const char* param, const char* bin, bool storageFp16);
static bool sg_deblur_pixels(const uint8_t* inPix, uint32_t inStride, uint8_t* outPix, uint32_t outStride, int w, int h, int tilesize, int prepad);
static bool sg_up_load_cfg(const char* param, const char* bin, bool vulkan, bool fp16, bool storageFp16);
static void sg_up_unload();
static bool sg_upscale_pixels_file(const uint8_t* inPix, uint32_t inStride, int w, int h,
                                   int tilesize, int prepad, const char* outPath,
                                   uint32_t outW, uint32_t outH, SgDeblurArena* a);

// v1.2.19: il loop del processo figlio. Parcheggiato su read() del
// campanello: un byte = un job nell'arena. Per OGNI job: carica NAFNet
// sul SUO device Vulkan (creato qui dentro, il padre non l'ha mai
// toccato), deblura a tile aggiornando l'heartbeat, BUTTA Net e
// allocator dedicati (l'ordine di Ale: la memoria torna al telefono
// dopo ogni operazione, vale anche nel processo isolato) e torna a
// dormire. Se un job fallisce, il figlio si AUTOCURA: distrugge e
// ricrea il SUO device Vulkan cosi' il prossimo job riparte pulito
// (qui e' sicuro: in questo processo non gira MAI il 4x, e un suo
// crash ammazza solo il figlio, non l'app).
static void sg_deblur_child_loop(int doorbellFd) {
    for (;;) {
        uint8_t bell = 0;
        ssize_t n = read(doorbellFd, &bell, 1);
        if (n <= 0) _exit(0);   // padre morto o pipe chiusa: si esce senza toccare niente
        SgDeblurArena* a = g_dbArena;
        if (a == nullptr || __atomic_load_n(&a->magic, __ATOMIC_RELAXED) != SG_DB_MAGIC) continue;
        // path del log e del crash report di QUESTO job: il figlio non
        // eredita i path impostati nel padre DOPO il fork
        strncpy(g_ncnnLogPath, a->logPath, sizeof(g_ncnnLogPath) - 1);
        g_ncnnLogPath[sizeof(g_ncnnLogPath) - 1] = '\0';
        strncpy(g_crashPath, a->crashPath, sizeof(g_crashPath) - 1);
        g_crashPath[sizeof(g_crashPath) - 1] = '\0';
        sg_install_crash_handler();
        const int w = (int) a->w;
        const int h = (int) a->h;
        const int tilesize = (int) a->tilesize;
        const int prepad = (int) a->prepad;
        __atomic_store_n(&a->heartbeat, 0, __ATOMIC_RELAXED);
        __atomic_store_n(&a->heartbeatMs, sg_monotonic_ms(), __ATOMIC_RELAXED);
        __atomic_store_n(&a->status, 2, __ATOMIC_RELEASE);
        // v1.2.20: mode 2 = UPSCALE 4x qui dentro (il padre non tocca MAI
        // piu' Vulkan per l'inferenza: il vkQueueSubmit -4 del log delle
        // 17:31 era il device del PADRE morto per il reset del driver
        // scatenato da QUESTO processo sotto carico NAFNet). Il device si
        // ricrea PRIMA di caricare il 4x: il veleno di NAFNet (matrice
        // v1.2.11-v1.2.17) non sopravvive alla ricreazione, e qui la
        // ricreazione e' sicura perche' in questo processo non vive altro.
        const uint32_t mode = __atomic_load_n(&a->mode, __ATOMIC_RELAXED);
        bool ok = false;
        if (mode == 2) {
            LOGI("4x isolato: job %u su %dx%d -> %ux%u (%d px, prepad %d)",
                 (unsigned) a->jobSeq, w, h, (unsigned) a->outW, (unsigned) a->outH, tilesize, prepad);
            // v1.2.21 (log 01/01: il 4x su Adreno 740 muore al PRIMO tile in
            // vulkan+fp32, col device ricreato fresco e il processo isolato
            // pulito: vkQueueSubmit -4 DETERMINISTICO, 5 volte su 5, mentre
            // il deblur NAFNet sullo stesso device gira che e' una meraviglia).
            // Non e' il device, e' la combinazione modello+configurazione.
            // REGOLE DI ALE (31/12 + 02/01): (1) TUTTO su GPU, MAI la CPU come
            // via d'uscita; (2) la config vincente si ricorda SOLO finche'
            // l'app e' APERTA (questo static vive nel figlio, che nasce
            // all'avvio dell'app e muore con lei): alla PROSSIMA apertura la
            // cascata riparte dal fp32 di sempre, per rivedere se nel
            // frattempo il driver ha cambiato umore; (3) la config che vince
            // NON si da' per buona: il motivo per cui le altre muoiono
            // finisce nel log (DIAGNOSI qui sotto), perche' Ale vuole SAPERE
            // perche' il fp32 non funziona, non solo che il fp16 gira.
            struct UpCfg { bool fp16; int tile; int prepad; bool storageFp16; };
            // v1.2.22 (ordine di Ale: "capire PERCHE' muore il 32, non
            // toglierlo"): la cascata ora mette il fp32 col tile PICCOLO
            // PRIMA di ogni fp16: nel log della .21 il fp16 tile 128 vinceva
            // e il fp32 tile 64 restava "non provata": nessuno sapeva se il
            // 32 muore sempre o solo col tile grosso. Ora si sa.
            // Config 4 (IBRIDA, solo se OGNI fp32 puro muore): blob/storage
            // in fp16 (picco di memoria dimezzato: e' il sospetto numero uno
            // del vkQueueSubmit -4: il driver Adreno resetta sotto il picco
            // del primo submit) ma ARITMETICA fp32 piena: se QUESTA va e il
            // fp32 puro no, la prova e' la MEMORIA e il 32 gira comunque.
            // v1.2.25 (log del 02/01: DF2K_JPEG VERDE e Nomos SFOCATO hanno
            // VINTO entrambi col "vulkan+fp32 tile 64" sputando spazzatura):
            // la IBRIDA sale PRIMA delle fp16 piene (REGOLA DI ALE: il fp32
            // non si toglie dalla cascata, ci si ferma alla prima config che
            // funziona). Ordine nuovo: fp32 puro -> IBRIDA -> fp16 piene.
            const UpCfg cfgs[] = {
                { false, tilesize, prepad, false },  // 0: fp32 puro, tile richiesto (128/10)
                { false, 64, 10, false },             // 1: fp32 puro, tile piccolo
                { false, tilesize, prepad, true },    // 2: IBRIDA: storage fp16, aritmetica fp32
                { true,  tilesize, prepad, true },    // 3: fp16, tile richiesto
                { true,  64, 10, true },              // 4: fp16, tile piccolo
            };
            const int nCfg = (int) (sizeof(cfgs) / sizeof(cfgs[0]));
            static int cfgOk = -1;   // vive nel FIGLIO: muore con l'app
            static bool primaVolta = true;
            if (primaVolta) {
                primaVolta = false;
                LOGI("4x isolato: app appena aperta, la cascata riparte dal fp32 tile %d di sempre", tilesize);
            }
            int ordine[8];
            int nOrdine = 0;
            if (cfgOk >= 0) ordine[nOrdine++] = cfgOk;   // la vincente della SESSIONE prima
            for (int i = 0; i < nCfg; i++) if (i != cfgOk) ordine[nOrdine++] = i;
            char perche[5][256];
            memset(perche, 0, sizeof(perche));
            for (int oi = 0; oi < nOrdine && !ok; oi++) {
                const int ci = ordine[oi];
                const UpCfg c = cfgs[ci];
                char cfgName[96];
                if (c.fp16) snprintf(cfgName, sizeof(cfgName), "vulkan+fp16 tile %d prepad %d", c.tile, c.prepad);
                else if (c.storageFp16) snprintf(cfgName, sizeof(cfgName), "vulkan+fp32aritm(storage fp16) tile %d prepad %d", c.tile, c.prepad);
                else snprintf(cfgName, sizeof(cfgName), "vulkan+fp32 tile %d prepad %d", c.tile, c.prepad);
                // v1.2.23: il nome della config finisce nell'arena: la UI
                // lo mostra sotto la percentuale del 4K (Ale vuole vedere
                // SEMPRE quale config gira, non solo "Elaboro in 4K...")
                strncpy(a->cfgName, cfgName, sizeof(a->cfgName) - 1);
                a->cfgName[sizeof(a->cfgName) - 1] = '\0';
                LOGI("4x isolato: provo %s", cfgName);
                ncnn::destroy_gpu_instance();
                ncnn::create_gpu_instance();
                // v1.2.22 (ordine di Ale: capire PERCHE' il fp32 muore): il
                // picco di memoria del processo, UNA volta sola per job:
                // il sospetto numero uno del vkQueueSubmit -4 e' il
                // PICCO DI MEMORIA dei blob fp32 del tile grande (il
                // doppio del fp16). FIX CI: vkdev->physical_device NON
                // e' un membro pubblico di ncnn::VulkanDevice (la CI e'
                // morta li'): il budget heap non si legge da fuori,
                // leggiamo VmHWM (picco RSS) e VmRSS (ora) da
                // /proc/self/status.
                if (oi == 0) {
                    FILE* st = fopen("/proc/self/status", "r");
                    if (st != nullptr) {
                        char ln[256];
                        unsigned long vhw = 0, vrss = 0;
                        while (fgets(ln, sizeof(ln), st) != nullptr) {
                            unsigned long v = 0;
                            if (sscanf(ln, "VmHWM: %lu", &v) == 1) vhw = v;
                            else if (sscanf(ln, "VmRSS: %lu", &v) == 1) vrss = v;
                        }
                        fclose(st);
                        LOGI("4x isolato: memoria processo: picco %.0f MB, ora %.0f MB", vhw / 1024.0, vrss / 1024.0);
                    }
                }
                if (!sg_up_load_cfg(a->upParamPath, a->upBinPath, true, c.fp16, c.storageFp16)) {
                    LOGE("4x isolato: caricamento %s rifiutato, passo alla prossima", cfgName);
                    snprintf(perche[ci], sizeof(perche[0]), "caricamento rifiutato da ncnn");
                    sg_up_unload();
                    continue;
                }
                g_upLastRc = 0;
                ok = sg_upscale_pixels_file(g_dbArenaIn, (uint32_t) (w * 4), w, h, c.tile, c.prepad,
                                            a->outPath, a->outW, a->outH, a);
                if (ok) {
                    cfgOk = ci;
                    LOGI("4x isolato: RIUSCITO con %s (me la ricordo SOLO per questa sessione: alla prossima apertura dell'app si riparte dal fp32)", cfgName);
                } else {
                    LOGE("4x isolato: %s fallito (%s, rc=%d), passo alla prossima", cfgName, g_upFail, g_upLastRc);
                    snprintf(perche[ci], sizeof(perche[0]), "%s (rc=%d)", g_upFail, g_upLastRc);
                    sg_up_unload();
                }
            }
            // DIAGNOSI (Ale, 02/01: "DEVI CAPIRE PERCHE' QUELLA 32 NON
            // FUNZIONA, NON DARE PER BUONA LA 16"): la matrice dei tentativi
            // dice la CAUSA, e il rc dice il modo:
            //   rc=-4  = VK_ERROR_DEVICE_LOST: il driver ha RESETTATO la GPU
            //            sotto il carico di quella configurazione
            //   rc=-2 / -100 = memoria Vulkan esaurita per quel tile
            //   fp32/128 morta ma fp32/64 viva  -> PICCO DI MEMORIA del tile grande
            //   fp32/128 e fp32/64 morte, una fp16 viva -> la VIA FP32 del driver
            //            e' rotta su questo telefono (shader fp32), non e' la memoria
            LOGI("4x isolato DIAGNOSI della cascata (perche' il fp32 non va?):");
            for (int i = 0; i < nCfg; i++) {
                char nome[96];
                if (cfgs[i].fp16) snprintf(nome, sizeof(nome), "vulkan+fp16 tile %d", cfgs[i].tile);
                else if (cfgs[i].storageFp16) snprintf(nome, sizeof(nome), "vulkan+fp32aritm(storage fp16) tile %d", cfgs[i].tile);
                else snprintf(nome, sizeof(nome), "vulkan+fp32 tile %d", cfgs[i].tile);
                if (i == cfgOk) {
                    LOGI("  %s: VA (config vincente di questa sessione)", nome);
                } else if (perche[i][0] != '\0') {
                    LOGI("  %s: MORTA: %s", nome, perche[i]);
                } else {
                    LOGI("  %s: non provata (la cascata si e' fermata prima)", nome);
                }
            }
            if (ok && cfgOk == 1) {
                LOGI("4x isolato DIAGNOSI: il fp32 PURO col tile PICCOLO va e quello col tile %d muore: il problema e' il PICCO DI MEMORIA del tile grande, non la via fp32: da qui in poi il 32 gira cosi'", tilesize);
            } else if (ok && cfgOk == 2) {
                LOGI("4x isolato DIAGNOSI: il fp32 puro muore a OGNI taglia ma la IBRIDA (storage fp16, aritmetica fp32) VA: il problema e' il PICCO DI MEMORIA (i blob fp32 del tile ammazzano il driver Adreno): il 32 gira con la matematica piena e la memoria leggera");
            } else if (ok && (cfgOk == 3 || cfgOk == 4)) {
                LOGI("4x isolato DIAGNOSI: il fp16 va e OGNI fp32 (pura e ibrida) e' morta: non e' solo la memoria: la via fp32 del driver e' ROTTA su questo telefono (guarda il rc del fp32 qui sopra: -4 = il driver resetta la GPU sotto il carico fp32). Da indagare coi log di ncnn");
            }
            if (!ok) {
                char prev[192];
                strncpy(prev, g_upFail, sizeof(prev) - 1);
                prev[sizeof(prev) - 1] = '\0';
                snprintf(g_upFail, sizeof(g_upFail),
                         "il 4x non gira su nessuna configurazione Vulkan di questo telefono (fp32/fp16, tile %d e 64): %s",
                         tilesize, prev);
            }
            // memoria restituita SUBITO dopo ogni job (ordine di Ale)
            sg_up_unload();
        } else {
            LOGI("deblur isolato: job %u su %dx%d (%d px, prepad %d)", (unsigned) a->jobSeq, w, h, tilesize, prepad);
            // v1.2.25 (log del 02/01: Fatality crasha con vkQueueSubmit -4 al
            // PRIMO tile in fp32 PURO, tile 256+16 = input 288x288, RRDB 995
            // layer): qui non c'e' mai stata una cascata, solo fp32 (e un
            // fallback cpu che NON si usa mai, REGOLA DI ALE). Ora: fp32 puro
            // -> pulizia Net/allocator + device Vulkan fresco -> IBRIDA
            // (storage fp16, aritmetica fp32). SEMPRE su GPU.
            if (sg_deblur_load_cfg(a->paramPath, a->binPath, false)) {
                ok = sg_deblur_pixels(g_dbArenaIn, (uint32_t) (w * 4), g_dbArenaOut, (uint32_t) (w * 4), w, h, tilesize, prepad);
            }
            if (!ok) {
                LOGE("deblur isolato: fp32 puro fallito (%s), provo la IBRIDA (storage fp16, aritmetica fp32)", g_debFail);
                delete g_debNet;
                g_debNet = nullptr;
                delete g_debBlobAlloc;
                g_debBlobAlloc = nullptr;
                delete g_debStagingAlloc;
                g_debStagingAlloc = nullptr;
                g_debLoaded = false;
                ncnn::destroy_gpu_instance();
                ncnn::create_gpu_instance();
                if (sg_deblur_load_cfg(a->paramPath, a->binPath, true)) {
                    ok = sg_deblur_pixels(g_dbArenaIn, (uint32_t) (w * 4), g_dbArenaOut, (uint32_t) (w * 4), w, h, tilesize, prepad);
                }
            }
            // memoria restituita SUBITO dopo ogni job (ordine di Ale)
            delete g_debNet;
            g_debNet = nullptr;
            delete g_debBlobAlloc;
            g_debBlobAlloc = nullptr;
            delete g_debStagingAlloc;
            g_debStagingAlloc = nullptr;
            g_debLoaded = false;
        }
        const char* fail = (mode == 2) ? g_upFail : g_debFail;
        if (ok) {
            a->reason[0] = '\0';
            LOGI("%s isolato completato", (mode == 2) ? "upscale 4x" : "deblur");
        } else {
            // AUTOCURA: il prossimo job riparte con un device Vulkan
            // fresco (nel figlio e' sicuro: qui non vive altro)
            LOGE("%s isolato fallito: %s, ricreo il mio device Vulkan per il prossimo job",
                 (mode == 2) ? "upscale 4x" : "deblur", fail);
            ncnn::destroy_gpu_instance();
            ncnn::create_gpu_instance();
            strncpy(a->reason, fail, sizeof(a->reason) - 1);
            a->reason[sizeof(a->reason) - 1] = '\0';
        }
        __atomic_store_n(&a->status, ok ? 3 : 4, __ATOMIC_RELEASE);
    }
}

// v1.2.18 (ristampa): crea l'arena condivisa e lancia il processo deblur.
// VA CHIAMATO PRIMA che il processo padre tocchi Vulkan (il Kotlin lo
// chiama all'inizio del check GPU, la prima cosa che tocca il nativo).
// LOG DEL 01/01 (ore 14:52 e 14:54): il figlio nato da fork NUDO si
// impallava per sempre dentro il caricamento NAFNet ("provo il
// caricamento vulkan+fp32" e poi piu' niente, nemmeno il banner): un
// fork eredita lo stato binder/ART/thread dell'app e il driver Adreno
// si blocca li'. FIX: fork + EXEC di un esecutivo nativo PULITO
// (libsg_deblur_worker.so, stessa cartella di questa libreria): il
// processo e' nuovo di zecca, come un tool ncnn da riga di comando.
// L'arena vive su memfd (la mmap anonima non sopravvive alla exec), il
// campanello su una pipe, e il worker conferma la partenza con un byte
// "R" su una seconda pipe: se la exec fallisce qui si vede SUBITO.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_nativeInitDeblurServer(JNIEnv*, jobject) {
    if (g_dbSrvReady) return JNI_TRUE;
    if (g_parentVulkanTouched) {
        LOGE("server deblur: il padre ha gia' toccato Vulkan, non posso partire ora (riavvia l'app)");
        return JNI_FALSE;
    }
    // path del worker: stessa cartella di questa libreria (nativeLibraryDir),
    // trovato con dladdr cosi' il Kotlin non deve passare niente
    Dl_info info;
    if (dladdr((void*) &Java_com_socialgrab_app_upscale_UpscaleNative_nativeInitDeblurServer, &info) == 0
            || info.dli_fname == nullptr || info.dli_fname[0] != '/') {
        LOGE("server deblur: non trovo il path della libreria nativa (dladdr)");
        return JNI_FALSE;
    }
    std::string workerPath(info.dli_fname);
    const size_t slash = workerPath.find_last_of('/');
    if (slash == std::string::npos) {
        LOGE("server deblur: path libreria strano (%s)", workerPath.c_str());
        return JNI_FALSE;
    }
    workerPath.resize(slash + 1);
    workerPath += "libsg_deblur_worker.so";
    if (access(workerPath.c_str(), X_OK) != 0) {
        LOGE("server deblur: esecutivo %s non eseguibile (%s): processo isolato impossibile",
             workerPath.c_str(), strerror(errno));
        return JNI_FALSE;
    }
    const size_t arenaBytes = sizeof(SgDeblurArena) + SG_DB_IN_BYTES + SG_DB_OUT_BYTES;
    // arena su memfd SENZA MFD_CLOEXEC: deve restare aperta attraversso la
    // exec perche' il worker la ri-mmappa dal numero di fd ereditato
    int arenaFd = (int) syscall(SYS_memfd_create, "sg_db_arena", 0);
    if (arenaFd < 0) {
        LOGE("server deblur: memfd_create fallita (%s)", strerror(errno));
        return JNI_FALSE;
    }
    if (ftruncate(arenaFd, (off_t) arenaBytes) != 0) {
        close(arenaFd);
        LOGE("server deblur: ftruncate dell'arena fallita (%s)", strerror(errno));
        return JNI_FALSE;
    }
    void* map = mmap(nullptr, arenaBytes, PROT_READ | PROT_WRITE, MAP_SHARED, arenaFd, 0);
    if (map == MAP_FAILED) {
        close(arenaFd);
        LOGE("server deblur: mmap dell'arena fallita (%s)", strerror(errno));
        return JNI_FALSE;
    }
    int bell[2];
    int ack[2];
    if (pipe(bell) != 0 || pipe(ack) != 0) {
        close(bell[0]); close(bell[1]);
        close(ack[0]); close(ack[1]);
        munmap(map, arenaBytes);
        close(arenaFd);
        LOGE("server deblur: pipe fallita (%s)", strerror(errno));
        return JNI_FALSE;
    }
    // l'arena si prepara PRIMA del fork: il worker la trova gia' pronta
    g_dbArena = (SgDeblurArena*) map;
    memset((void*) g_dbArena, 0, sizeof(SgDeblurArena));
    __atomic_store_n(&g_dbArena->magic, SG_DB_MAGIC, __ATOMIC_RELAXED);
    g_dbArenaIn = (uint8_t*) map + 4096;
    g_dbArenaOut = (uint8_t*) map + 4096 + SG_DB_IN_BYTES;
    pid_t pid = fork();
    if (pid < 0) {
        close(bell[0]); close(bell[1]);
        close(ack[0]); close(ack[1]);
        munmap(map, arenaBytes);
        close(arenaFd);
        g_dbArena = nullptr;
        g_dbArenaIn = nullptr;
        g_dbArenaOut = nullptr;
        LOGE("server deblur: fork fallito (%s)", strerror(errno));
        return JNI_FALSE;
    }
    if (pid == 0) {
        // FIGLIO (prima della exec): solo chiusure, numeri e execv. Il
        // numero del fd dell'arena passa in argv: la exec mantiene aperti
        // i fd senza CLOEXEC
        close(bell[1]);
        close(ack[0]);
        char a1[16], a2[16], a3[32], a4[16];
        snprintf(a1, sizeof(a1), "%d", bell[0]);
        snprintf(a2, sizeof(a2), "%d", arenaFd);
        snprintf(a3, sizeof(a3), "%llu", (unsigned long long) arenaBytes);
        snprintf(a4, sizeof(a4), "%d", ack[1]);
        char* const av[6] = { (char*) workerPath.c_str(), a1, a2, a3, a4, nullptr };
        execv(workerPath.c_str(), av);
        _exit(127);   // exec fallita: il padre la vede come EOF sull'ack
    }
    // PADRE: chiude tutto quello che non serve e aspetta l'"R" del worker
    close(bell[0]);
    close(ack[1]);
    close(arenaFd);   // la mmap resta viva: il worker usa il suo fd ereditato
    struct pollfd pf;
    pf.fd = ack[0];
    pf.events = POLLIN;
    pf.revents = 0;
    bool ready = false;
    const int pr = poll(&pf, 1, 5000);
    if (pr == 1 && (pf.revents & POLLIN)) {
        uint8_t b = 0;
        if (read(ack[0], &b, 1) == 1 && b == 'R') ready = true;
    }
    close(ack[0]);
    if (!ready) {
        int st = 0;
        kill(pid, SIGKILL);
        waitpid(pid, &st, 0);
        close(bell[1]);
        munmap(map, arenaBytes);
        g_dbArena = nullptr;
        g_dbArenaIn = nullptr;
        g_dbArenaOut = nullptr;
        LOGE("server deblur: il processo isolato non e' partito (exec o avvio falliti), il deblur restera' disperato finche' non riavvii");
        return JNI_FALSE;
    }
    g_dbSrvPid = pid;
    g_dbSrvFd = bell[1];
    g_dbSrvReady = true;
    LOGI("server deblur pronto: processo isolato VERO (exec, pid %d), il padre non eseguira' MAI NAFNet, il 4x resta solo per l'upscale", (int) pid);
    return JNI_TRUE;
}

// v1.2.17: libera SOLO il deblur (pesi + allocator dedicati) senza toccare
// il device Vulkan e senza toccare il 4x: serve per il "Solo 4K" di Ale,
// che cosi' gira con la GPU tutta per se' come nell'era v1.2.5-v1.2.12
extern "C" JNIEXPORT void JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_nativeFreeDeblur(JNIEnv*, jobject) {
    // v1.2.19: il deblur non vive piu' in questo processo: gira nel
    // processo isolato e butta da solo Net e allocator dopo OGNI job.
    // Qui non c'e' piu' niente da liberare (e non si tocca MAI il device
    // Vulkan del padre, che resta vergine per il 4x).
    LOGI("deblur: niente da liberare nel padre (gira isolato, si libera da solo dopo ogni job)");
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_vulkanOk(JNIEnv*, jobject) {
    // v1.2.19: questa chiamata inizializza Vulkan NEL PADRE: da qui in poi
    // un fork erediterebbe handle non validi e il server deblur non si puo'
    // piu' creare (il Kotlin lo chiama PRIMA di questa, vedi checkGpu)
    g_parentVulkanTouched = true;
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
    // v1.2.20 (IL FIX DECISIVO, log 01/01 ore 17:31: vkQueueSubmit -4 nel
    // padre): il 4x NON si carica e NON gira piu' nel processo dell'app.
    // Un reset del driver Adreno ammazza i device Vulkan di TUTTI i
    // processi: finche' il padre aveva un device, il 4x poteva morire.
    // Ora il padre non fa MAI inferenza Vulkan: qui si mettono da parte i
    // path dei file del modello e si controlla che il processo isolato
    // sia VIVO. Il caricamento vero lo fa il figlio, sul suo Vulkan
    // (ricreato fresco), quando arriva il job dell'upscale.
    const char* p = env->GetStringUTFChars(jParam, nullptr);
    const char* b = env->GetStringUTFChars(jBin, nullptr);
    if (p) {
        strncpy(g_upParamPath, p, sizeof(g_upParamPath) - 1);
        g_upParamPath[sizeof(g_upParamPath) - 1] = '\0';
    }
    if (b) {
        strncpy(g_upBinPath, b, sizeof(g_upBinPath) - 1);
        g_upBinPath[sizeof(g_upBinPath) - 1] = '\0';
    }
    env->ReleaseStringUTFChars(jParam, p);
    env->ReleaseStringUTFChars(jBin, b);
    if (g_upParamPath[0] == '\0' || g_upBinPath[0] == '\0') {
        snprintf(g_upFail, sizeof(g_upFail), "percorso del modello 4x mancante");
        LOGE("loadModel: %s", g_upFail);
        return JNI_FALSE;
    }
    if (!g_dbSrvReady || (kill(g_dbSrvPid, 0) != 0 && errno == ESRCH)) {
        g_dbSrvReady = false;
        snprintf(g_upFail, sizeof(g_upFail), "il processo 4K non e' attivo (riavvia l'app per riaverlo)");
        LOGE("loadModel: %s", g_upFail);
        return JNI_FALSE;
    }
    LOGI("modello 4x pronto nel processo isolato (pid %d): il padre non tocchera' MAI Vulkan per il 4x", (int) g_dbSrvPid);
    return JNI_TRUE;
}

// v1.2.19: il deblur NON si carica piu' nel processo padre (avvelenava
// il driver per l'upscale: vedi il commento in testa al file). Qui si
// mettono da parte i path dei file del modello e si controlla che il
// processo figlio sia VIVO: il caricamento vero lo fa il figlio, sul suo
// Vulkan, quando arriva il job del deblur. Nessun tocco di Vulkan qui.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_loadDeblur(JNIEnv* env, jobject, jstring jParam, jstring jBin) {
    const char* p = env->GetStringUTFChars(jParam, nullptr);
    const char* b = env->GetStringUTFChars(jBin, nullptr);
    if (p) {
        strncpy(g_debParamPath, p, sizeof(g_debParamPath) - 1);
        g_debParamPath[sizeof(g_debParamPath) - 1] = '\0';
    }
    if (b) {
        strncpy(g_debBinPath, b, sizeof(g_debBinPath) - 1);
        g_debBinPath[sizeof(g_debBinPath) - 1] = '\0';
    }
    env->ReleaseStringUTFChars(jParam, p);
    env->ReleaseStringUTFChars(jBin, b);
    if (!g_dbSrvReady || (kill(g_dbSrvPid, 0) != 0 && errno == ESRCH)) {
        g_dbSrvReady = false;
        snprintf(g_debFail, sizeof(g_debFail),
                 "il processo deblur non e' attivo (riavvia l'app per riaverlo)");
        LOGE("deblur: %s", g_debFail);
        return JNI_FALSE;
    }
    LOGI("deblur pronto nel processo isolato (pid %d): NAFNet non toccera' mai il Vulkan del padre", (int) g_dbSrvPid);
    return JNI_TRUE;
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

// v1.2.23 (richiesta di Ale): il nome della config Vulkan che il processo
// isolato sta provando ADESSO nella cascata del 4x (es. "vulkan+fp32 tile
// 64 prepad 10"). La UI lo mostra sotto la percentuale del 4K: Ale vuole
// vedere SEMPRE quale config gira. Stringa vuota se non c'e' niente in corso.
extern "C" JNIEXPORT jstring JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_nativeUpscaleConfigName(JNIEnv* env, jobject) {
    if (g_dbArena == nullptr || g_dbArena->cfgName[0] == '\0') return env->NewStringUTF("");
    return env->NewStringUTF(g_dbArena->cfgName);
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
    // v1.2.19: il deblur vive nel processo isolato e ricarica TUTTO dal
    // pacchetto a ogni job: qui non c'e' piu' uno stato da invalidare
    LOGI("deblur: stato invalidato (il processo isolato riparte dai file alla prossima)");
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

// v1.2.20: UPSCALE 4x NEL PROCESSO ISOLATO (stesso schema del deblur): il
// padre copia la foto nell'arena, suona il campanello e aspetta. Il figlio
// ricrea il SUO device Vulkan, carica il 4x, elabora a tile e scrive il
// risultato (fino a 256 MB RGBA) su un FILE: l'arena da 24 MB non lo puo'
// contenere. Il padre rilegge il file riga per riga nel bitmap di uscita
// e lo cancella. Qui il padre fa SOLO copie di memoria e attesa: NESSUN
// Vulkan, MAI. Un reset del driver non puo' piu' uccidere il 4x perche'
// in questo processo non c'e' piu' un device da uccidere.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_upscaleBitmapIsolated(
        JNIEnv* env, jobject, jobject bmpIn, jobject bmpOut, jint tilesize, jint prepad, jstring jOutPath) {
    if (tilesize < 16) tilesize = 128;
    if (prepad < 0) prepad = 0;
    // v1.2.12 (fix freeze di Ale): mai aspettare il mutex all'infinito
    if (!g_runMutex.try_lock()) {
        snprintf(g_upFail, sizeof(g_upFail),
                 "un altro 4K e' ancora in corso nel processo (chiudi e riapri l'app se si e' bloccato)");
        LOGE("4x isolato: un altro lavoro 4K tiene il mutex, esco senza aspettare");
        return JNI_FALSE;
    }
    jboolean result = JNI_FALSE;
    AndroidBitmapInfo inInfo, outInfo;
    uint8_t* inPix = nullptr;
    uint8_t* outPix = nullptr;
    bool inLocked = false;
    bool outLocked = false;
    do {
        if (g_dbArena == nullptr || !g_dbSrvReady) {
            snprintf(g_upFail, sizeof(g_upFail), "il processo 4K non e' attivo (riavvia l'app per riaverlo)");
            LOGE("4x isolato: %s", g_upFail);
            break;
        }
        if (kill(g_dbSrvPid, 0) != 0 && errno == ESRCH) {
            g_dbSrvReady = false;
            snprintf(g_upFail, sizeof(g_upFail), "il processo 4K e' morto (riavvia l'app per riaverlo)");
            LOGE("4x isolato: %s", g_upFail);
            break;
        }
        if (g_upParamPath[0] == '\0' || g_upBinPath[0] == '\0') {
            snprintf(g_upFail, sizeof(g_upFail), "il modello 4x non e' stato preparato");
            LOGE("4x isolato: %s", g_upFail);
            break;
        }
        if (AndroidBitmap_getInfo(env, bmpIn, &inInfo) != ANDROID_BITMAP_RESULT_SUCCESS) break;
        if (AndroidBitmap_getInfo(env, bmpOut, &outInfo) != ANDROID_BITMAP_RESULT_SUCCESS) break;
        if (inInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || outInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
            LOGE("bitmap non RGBA_8888");
            break;
        }
        const int w = (int) inInfo.width;
        const int h = (int) inInfo.height;
        if ((int) outInfo.width != w * 4 || (int) outInfo.height != h * 4) {
            LOGE("4x isolato: bitmap out %dx%d attesa %dx%d", (int) outInfo.width, (int) outInfo.height, w * 4, h * 4);
            break;
        }
        if ((size_t) w * h * 4u > SG_DB_IN_BYTES) {
            snprintf(g_upFail, sizeof(g_upFail), "foto troppo grande per il 4K isolato (%d x %d)", w, h);
            LOGE("4x isolato: %s", g_upFail);
            break;
        }
        char outPathLocal[512];
        outPathLocal[0] = '\0';
        {
            const char* op = env->GetStringUTFChars(jOutPath, nullptr);
            if (op == nullptr || op[0] == '\0') {
                if (op != nullptr) env->ReleaseStringUTFChars(jOutPath, op);
                snprintf(g_upFail, sizeof(g_upFail), "percorso del file risultato mancante");
                LOGE("4x isolato: %s", g_upFail);
                break;
            }
            strncpy(outPathLocal, op, sizeof(outPathLocal) - 1);
            outPathLocal[sizeof(outPathLocal) - 1] = '\0';
            env->ReleaseStringUTFChars(jOutPath, op);
        }
        if (AndroidBitmap_lockPixels(env, bmpIn, (void**) &inPix) != ANDROID_BITMAP_RESULT_SUCCESS) break;
        inLocked = true;
        if (AndroidBitmap_lockPixels(env, bmpOut, (void**) &outPix) != ANDROID_BITMAP_RESULT_SUCCESS) break;
        outLocked = true;
        // copia l'input nell'arena condivisa
        for (int y = 0; y < h; y++) {
            memcpy(g_dbArenaIn + (size_t) y * w * 4, inPix + (size_t) y * inInfo.stride, (size_t) w * 4);
        }
        SgDeblurArena* a = g_dbArena;
        a->w = (uint32_t) w;
        a->h = (uint32_t) h;
        a->tilesize = (uint32_t) tilesize;
        a->prepad = (uint32_t) prepad;
        strncpy(a->paramPath, g_debParamPath, sizeof(a->paramPath) - 1);
        a->paramPath[sizeof(a->paramPath) - 1] = '\0';
        strncpy(a->binPath, g_debBinPath, sizeof(a->binPath) - 1);
        a->binPath[sizeof(a->binPath) - 1] = '\0';
        strncpy(a->upParamPath, g_upParamPath, sizeof(a->upParamPath) - 1);
        a->upParamPath[sizeof(a->upParamPath) - 1] = '\0';
        strncpy(a->upBinPath, g_upBinPath, sizeof(a->upBinPath) - 1);
        a->upBinPath[sizeof(a->upBinPath) - 1] = '\0';
        strncpy(a->outPath, outPathLocal, sizeof(a->outPath) - 1);
        a->outPath[sizeof(a->outPath) - 1] = '\0';
        strncpy(a->logPath, g_ncnnLogPath, sizeof(a->logPath) - 1);
        a->logPath[sizeof(a->logPath) - 1] = '\0';
        strncpy(a->crashPath, g_crashPath, sizeof(a->crashPath) - 1);
        a->crashPath[sizeof(a->crashPath) - 1] = '\0';
        a->outW = (uint32_t) (w * 4);
        a->outH = (uint32_t) (h * 4);
        a->reason[0] = '\0';
        a->cfgName[0] = '\0';   // v1.2.23: niente nome vecchio durante il job nuovo
        a->jobSeq = __atomic_load_n(&a->jobSeq, __ATOMIC_RELAXED) + 1;
        __atomic_store_n(&a->heartbeat, 0, __ATOMIC_RELAXED);
        __atomic_store_n(&a->heartbeatMs, sg_monotonic_ms(), __ATOMIC_RELAXED);
        __atomic_store_n(&a->mode, 2, __ATOMIC_RELAXED);
        __atomic_store_n(&a->status, 1, __ATOMIC_RELEASE);
        int tilesTotal = 0;
        for (int ty = 0; ty < h; ty += tilesize)
            for (int tx = 0; tx < w; tx += tilesize) tilesTotal++;
        g_tilesTotal = tilesTotal;
        g_tilesDone = 0;
        uint8_t bell = 1;
        if (write(g_dbSrvFd, &bell, 1) != 1) {
            g_dbSrvReady = false;
            snprintf(g_upFail, sizeof(g_upFail), "il campanello del processo 4K e' rotto");
            LOGE("4x isolato: %s", g_upFail);
            break;
        }
        LOGI("4x isolato: job spedito al processo isolato (pid %d, %dx%d -> %dx%d, %d tile)",
             (int) g_dbSrvPid, w, h, w * 4, h * 4, tilesTotal);
        const uint64_t startedMs = sg_monotonic_ms();
        bool done = false;
        while (!done) {
            usleep(50000);   // 50 ms tra un check e l'altro
            const uint32_t st = __atomic_load_n(&a->status, __ATOMIC_ACQUIRE);
            g_tilesDone = (int) __atomic_load_n(&a->heartbeat, __ATOMIC_RELAXED);
            // v1.2.23: il totale del figlio (config in CORSO) vince sul
            // conteggio del padre (fatto col tile della prima config)
            const uint32_t ct = __atomic_load_n(&a->heartbeatTot, __ATOMIC_RELAXED);
            if (ct > 0) g_tilesTotal = (int) ct;
            if (st == 3 || st == 4) {
                done = true;
                break;
            }
            // il figlio e' morto? (crash nativo: il rapporto e' nel file crash)
            int wl = 0;
            const pid_t wp = waitpid(g_dbSrvPid, &wl, WNOHANG);
            if (wp == g_dbSrvPid || (wp < 0 && errno == ECHILD)) {
                g_dbSrvReady = false;
                char why[96];
                if (wp == g_dbSrvPid && WIFSIGNALED(wl)) snprintf(why, sizeof(why), "signal %d", WTERMSIG(wl));
                else if (wp == g_dbSrvPid) snprintf(why, sizeof(why), "codice %d", WEXITSTATUS(wl));
                else snprintf(why, sizeof(why), "processo scomparso");
                snprintf(g_upFail, sizeof(g_upFail),
                         "il processo 4K e' morto (%s): vedi il rapporto crash, riavvia l'app per riaverlo", why);
                LOGE("4x isolato: %s", g_upFail);
                break;
            }
            // heartbeat fermo da piu' di 3 minuti = figlio bloccato
            const uint64_t hb = __atomic_load_n(&a->heartbeatMs, __ATOMIC_RELAXED);
            if (sg_monotonic_ms() - hb > 180000ull) {
                kill(g_dbSrvPid, SIGKILL);
                int ignored = 0;
                waitpid(g_dbSrvPid, &ignored, 0);
                g_dbSrvReady = false;
                snprintf(g_upFail, sizeof(g_upFail),
                         "il processo 4K era bloccato (heartbeat fermo da %llu s): l'ho ammazzato, riavvia l'app",
                         (unsigned long long) ((sg_monotonic_ms() - hb) / 1000ull));
                LOGE("4x isolato: %s", g_upFail);
                break;
            }
        }
        if (!done) break;   // il motivo e' gia' in g_upFail
        if (__atomic_load_n(&a->status, __ATOMIC_ACQUIRE) == 4) {
            snprintf(g_upFail, sizeof(g_upFail), "%s",
                     a->reason[0] != '\0' ? a->reason : "elaborazione 4x non riuscita nel processo isolato");
            LOGE("4x isolato fallito: %s", g_upFail);
            break;
        }
        // il risultato 4x sta nel file: lo si copia nel bitmap di uscita
        const int fd = open(outPathLocal, O_RDONLY);
        if (fd < 0) {
            snprintf(g_upFail, sizeof(g_upFail), "il processo 4K non ha lasciato il risultato");
            LOGE("4x isolato: %s", g_upFail);
            break;
        }
        bool readOk = true;
        const int W = w * 4;
        const int H = h * 4;
        for (int y = 0; y < H && readOk; y++) {
            uint8_t* dst = outPix + (size_t) y * outInfo.stride;
            const size_t need = (size_t) W * 4;
            size_t got = 0;
            while (got < need) {
                const ssize_t r = read(fd, dst + got, need - got);
                if (r <= 0) { readOk = false; break; }
                got += (size_t) r;
            }
        }
        close(fd);
        unlink(outPathLocal);
        if (!readOk) {
            snprintf(g_upFail, sizeof(g_upFail), "il file del risultato 4x e' incompleto");
            LOGE("4x isolato: %s", g_upFail);
            break;
        }
        madvise(g_dbArenaIn, SG_DB_IN_BYTES, MADV_DONTNEED);
        madvise(g_dbArenaOut, SG_DB_OUT_BYTES, MADV_DONTNEED);
        g_tilesDone = g_tilesTotal.load();
        result = JNI_TRUE;
        LOGI("upscale 4x completato nel processo isolato (%llu s)",
             (unsigned long long) ((sg_monotonic_ms() - startedMs) / 1000ull));
    } while (false);
    if (outLocked) AndroidBitmap_unlockPixels(env, bmpOut);
    if (inLocked) AndroidBitmap_unlockPixels(env, bmpIn);
    g_runMutex.unlock();
    return result;
}

// v1.2.6: DEBLUR NAFNet, stessa dimensione. Il modello vuole RGB in [0,1]
// e restituisce [0,1] (verificato dal demo OpenCV: blobFromImage con scala
// 0.00392 e swapRB, output rimoltiplicato per 255).
// v1.2.7: il modello convertito e' STATICO (trace a tilesize + 2*prepad in
// convert_deblur.sh): OGNI tile viaggia a dimensione fissa TS x TS, anche
// quelli di bordo, riempiendo per replicazione dal buffer pad. Un tile di
// bordo piu' piccolo farebbe sbagliare i reshape interni del grafo.
// v1.2.19: deblurBitmap NON tocca piu' ncnn: spedisce la foto al
// processo figlio isolato (arena condivisa + campanello) e aspetta il
// risultato. Il padre qui fa solo copie di memoria e attesa: NESSUN
// Vulkan, MAI. Se il figlio muore o si blocca (heartbeat fermo da 3
// minuti), lo si ammazza, il motivo finisce nel log di Ale e la catena
// chiede se continuare senza deblur: l'app VIVE comunque.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_socialgrab_app_upscale_UpscaleNative_deblurBitmap(
        JNIEnv* env, jobject, jobject bmpIn, jobject bmpOut, jint tilesize, jint prepad) {
    // v1.2.12 (fix freeze di Ale): se il mutex e' gia' preso c'e' un 4K
    // ZOMBIA nel processo: si esce subito col motivo chiaro
    if (!g_runMutex.try_lock()) {
        snprintf(g_debFail, sizeof(g_debFail),
                 "un altro 4K e' ancora in corso nel processo (chiudi e riapri l'app se si e' bloccato)");
        LOGE("deblur: un altro lavoro 4K tiene il mutex, esco senza aspettare");
        return JNI_FALSE;
    }
    jboolean result = JNI_FALSE;
    AndroidBitmapInfo inInfo, outInfo;
    uint8_t* inPix = nullptr;
    uint8_t* outPix = nullptr;
    bool inLocked = false;
    bool outLocked = false;
    do {
        if (g_dbArena == nullptr || !g_dbSrvReady) {
            snprintf(g_debFail, sizeof(g_debFail),
                     "il processo deblur non e' attivo (riavvia l'app per riaverlo)");
            LOGE("deblur: %s", g_debFail);
            break;
        }
        if (kill(g_dbSrvPid, 0) != 0 && errno == ESRCH) {
            g_dbSrvReady = false;
            snprintf(g_debFail, sizeof(g_debFail),
                     "il processo deblur e' morto (riavvia l'app per riaverlo)");
            LOGE("deblur: %s", g_debFail);
            break;
        }
        if (AndroidBitmap_getInfo(env, bmpIn, &inInfo) != ANDROID_BITMAP_RESULT_SUCCESS) break;
        if (AndroidBitmap_getInfo(env, bmpOut, &outInfo) != ANDROID_BITMAP_RESULT_SUCCESS) break;
        if (inInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || outInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
            LOGE("bitmap non RGBA_8888");
            break;
        }
        const int w = (int) inInfo.width;
        const int h = (int) inInfo.height;
        if ((int) outInfo.width != w || (int) outInfo.height != h) {
            LOGE("deblur: bitmap out %dx%d attesa %dx%d", (int) outInfo.width, (int) outInfo.height, w, h);
            break;
        }
        if ((size_t) w * h * 4u > SG_DB_IN_BYTES) {
            snprintf(g_debFail, sizeof(g_debFail), "foto troppo grande per il deblur isolato (%d x %d)", w, h);
            LOGE("deblur: %s", g_debFail);
            break;
        }
        if (AndroidBitmap_lockPixels(env, bmpIn, (void**) &inPix) != ANDROID_BITMAP_RESULT_SUCCESS) break;
        inLocked = true;
        if (AndroidBitmap_lockPixels(env, bmpOut, (void**) &outPix) != ANDROID_BITMAP_RESULT_SUCCESS) break;
        outLocked = true;
        // copia l'input nell'arena condivisa (li' lo stride e' w*4 compattissimo)
        for (int y = 0; y < h; y++) {
            memcpy(g_dbArenaIn + (size_t) y * w * 4, inPix + (size_t) y * inInfo.stride, (size_t) w * 4);
        }
        SgDeblurArena* a = g_dbArena;
        a->w = (uint32_t) w;
        a->h = (uint32_t) h;
        a->tilesize = (uint32_t) tilesize;
        a->prepad = (uint32_t) prepad;
        // v1.2.21 (IL VERME del log 01/01): qui NON si scriveva MAI a->mode.
        // Il primo deblur andava bene perche' l'arena nasceva con mode=0
        // (il figlio lo smistava sul ramo else), ma dopo il PRIMO job 4x
        // (mode=2) OGNI deblur finiva smistato come UPSCALE: modello 4x
        // caricato coi tile del deblur e outW/outH di un lavoro vecchio.
        // Adesso il deblur si FIRMA sempre, prima del campanello.
        __atomic_store_n(&a->mode, 1, __ATOMIC_RELAXED);
        a->outW = (uint32_t) w;
        a->outH = (uint32_t) h;
        strncpy(a->paramPath, g_debParamPath, sizeof(a->paramPath) - 1);
        a->paramPath[sizeof(a->paramPath) - 1] = '\0';
        strncpy(a->binPath, g_debBinPath, sizeof(a->binPath) - 1);
        a->binPath[sizeof(a->binPath) - 1] = '\0';
        strncpy(a->logPath, g_ncnnLogPath, sizeof(a->logPath) - 1);
        a->logPath[sizeof(a->logPath) - 1] = '\0';
        strncpy(a->crashPath, g_crashPath, sizeof(a->crashPath) - 1);
        a->crashPath[sizeof(a->crashPath) - 1] = '\0';
        a->reason[0] = '\0';
        a->jobSeq = __atomic_load_n(&a->jobSeq, __ATOMIC_RELAXED) + 1;
        __atomic_store_n(&a->heartbeat, 0, __ATOMIC_RELAXED);
        __atomic_store_n(&a->heartbeatMs, sg_monotonic_ms(), __ATOMIC_RELAXED);
        __atomic_store_n(&a->status, 1, __ATOMIC_RELEASE);
        // l'avanzamento del deblur resta visibile a progress() anche adesso
        int tilesTotal = 0;
        for (int ty = 0; ty < h; ty += tilesize)
            for (int tx = 0; tx < w; tx += tilesize) tilesTotal++;
        g_tilesTotal = tilesTotal;
        g_tilesDone = 0;
        uint8_t bell = 1;
        if (write(g_dbSrvFd, &bell, 1) != 1) {
            g_dbSrvReady = false;
            snprintf(g_debFail, sizeof(g_debFail), "il campanello del processo deblur e' rotto");
            LOGE("deblur: %s", g_debFail);
            break;
        }
        LOGI("deblur: job spedito al processo isolato (pid %d, %dx%d, %d tile)", (int) g_dbSrvPid, w, h, tilesTotal);
        const uint64_t startedMs = sg_monotonic_ms();
        bool done = false;
        while (!done) {
            usleep(50000);   // 50 ms di attesa tra un check e l'altro
            const uint32_t st = __atomic_load_n(&a->status, __ATOMIC_ACQUIRE);
            g_tilesDone = (int) __atomic_load_n(&a->heartbeat, __ATOMIC_RELAXED);
            // v1.2.23: totale del figlio, come nel 4x
            const uint32_t ct = __atomic_load_n(&a->heartbeatTot, __ATOMIC_RELAXED);
            if (ct > 0) g_tilesTotal = (int) ct;
            if (st == 3 || st == 4) {
                done = true;
                break;
            }
            // il figlio e' morto? (crash nativo: il rapporto e' nel file crash)
            int wl = 0;
            const pid_t wp = waitpid(g_dbSrvPid, &wl, WNOHANG);
            if (wp == g_dbSrvPid || (wp < 0 && errno == ECHILD)) {
                g_dbSrvReady = false;
                char why[96];
                if (wp == g_dbSrvPid && WIFSIGNALED(wl)) snprintf(why, sizeof(why), "signal %d", WTERMSIG(wl));
                else if (wp == g_dbSrvPid) snprintf(why, sizeof(why), "codice %d", WEXITSTATUS(wl));
                else snprintf(why, sizeof(why), "processo scomparso");
                snprintf(g_debFail, sizeof(g_debFail),
                         "il processo deblur e' morto (%s): vedi il rapporto crash, riavvia l'app per riaverlo", why);
                LOGE("deblur: %s", g_debFail);
                break;
            }
            // heartbeat fermo da piu' di 3 minuti = figlio bloccato
            const uint64_t hb = __atomic_load_n(&a->heartbeatMs, __ATOMIC_RELAXED);
            if (sg_monotonic_ms() - hb > 180000ull) {
                kill(g_dbSrvPid, SIGKILL);
                int ignored = 0;
                waitpid(g_dbSrvPid, &ignored, 0);
                g_dbSrvReady = false;
                snprintf(g_debFail, sizeof(g_debFail),
                         "il processo deblur era bloccato (heartbeat fermo da %llu s): l'ho ammazzato, riavvia l'app per il deblur",
                         (unsigned long long) ((sg_monotonic_ms() - hb) / 1000ull));
                LOGE("deblur: %s", g_debFail);
                break;
            }
        }
        if (!done) break;   // il motivo e' gia' in g_debFail
        if (__atomic_load_n(&a->status, __ATOMIC_ACQUIRE) == 4) {
            snprintf(g_debFail, sizeof(g_debFail), "%s",
                     a->reason[0] != '\0' ? a->reason : "elaborazione non riuscita nel processo isolato");
            LOGE("deblur isolato fallito: %s", g_debFail);
            break;
        }
        // copia il risultato dal processo isolato al bitmap di uscita
        for (int y = 0; y < h; y++) {
            memcpy(outPix + (size_t) y * outInfo.stride, g_dbArenaOut + (size_t) y * w * 4, (size_t) w * 4);
        }
        // v1.2.19 (ordine di Ale): le pagine dell'arena tornano al telefono
        madvise(g_dbArenaIn, SG_DB_IN_BYTES, MADV_DONTNEED);
        madvise(g_dbArenaOut, SG_DB_OUT_BYTES, MADV_DONTNEED);
        g_tilesDone = g_tilesTotal.load();
        result = JNI_TRUE;
        LOGI("deblur completato nel processo isolato (%llu s)",
             (unsigned long long) ((sg_monotonic_ms() - startedMs) / 1000ull));
    } while (false);
    if (outLocked) AndroidBitmap_unlockPixels(env, bmpOut);
    if (inLocked) AndroidBitmap_unlockPixels(env, bmpIn);
    g_runMutex.unlock();
    return result;
}

// v1.2.19: caricamento NAFNet nel PROCESSO FIGLIO. Niente guardie
// sigsetjmp qui: un crash ammazza solo il figlio, il padre lo vede con
// waitpid e lo racconta nel log (isolamento totale, meglio di ogni
// guardia). Stesse opzioni di sempre: vulkan TUTTO fp32 (mai fp16,
// v1.2.12), allocator dedicati (v1.2.16), cpu solo come ultima spiaggia.
// v1.2.25: caricamento del deblur a configurazione ESPLICITA (stessa
// struttura di sg_up_load_cfg). storageFp16 = IBRIDA: blob/storage in fp16
// (picco di memoria dimezzato: e' il sospetto del vkQueueSubmit -4 di
// Fatality col tile 256) ma ARITMETICA fp32 piena. Qui dentro e' SEMPRE
// vulkan (REGOLA DI ALE: mai CPU come fix).
static bool sg_deblur_load_cfg(const char* param, const char* bin, bool storageFp16) {
    g_phase = "load deblur";
    char nomeBuf[96];
    if (storageFp16) snprintf(nomeBuf, sizeof(nomeBuf), "vulkan+fp32aritm(storage fp16)");
    else snprintf(nomeBuf, sizeof(nomeBuf), "vulkan+fp32");
    const char* nome = nomeBuf;
    LOGI("deblur: provo il caricamento %s", nome);
    snprintf(g_debFail, sizeof(g_debFail), "caricamento %s non riuscito", nome);
    ncnn::Net* net = new ncnn::Net();
    net->opt.use_vulkan_compute = true;
    net->opt.use_fp16_packed = storageFp16;   // v1.2.12: mai fp16 pieno; IBRIDA = solo storage
    net->opt.use_fp16_storage = storageFp16;
    net->opt.use_fp16_arithmetic = false;
    net->opt.use_int8_storage = false;   // v1.2.7: int8 storage = colori sfasati
    net->opt.use_int8_arithmetic = false;
    // v1.2.16: allocator DEDICATI: i tensori intermedi si buttano con
    // l'allocator DOPO la corsa, non restano appesi al device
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
    const bool loaded = net->load_param(param) == 0 && net->load_model(bin) == 0;
    if (loaded) {
        delete g_debNet;
        g_debNet = net;
        delete g_debBlobAlloc;
        g_debBlobAlloc = blobAlloc;
        delete g_debStagingAlloc;
        g_debStagingAlloc = stagingAlloc;
        g_debLoaded = true;
        g_debFail[0] = '\0';
        LOGI("modello deblur caricato (%s)", nome);
        return true;
    }
    LOGE("deblur: caricamento %s rifiutato da ncnn", nome);
    int shown = 0;
    for (const auto& blob : net->blobs()) {
        if (shown++ >= 10) break;
        LOGE("  blob: %s", blob.name.c_str());
    }
    delete net;
    delete blobAlloc;
    delete stagingAlloc;
    return false;
}

// v1.2.25: sg_deblur_load e' ora un WRAPPER: prima il vulkan+fp32 di sempre
// (sg_deblur_load_cfg), poi il fallback cpu SOLO qui (percorso preesistente
// che NON passa dal processo figlio: nel figlio la mini-cascata chiama
// direttamente la cfg, mai la cpu).
static bool sg_deblur_load(const char* param, const char* bin) {
    if (g_debLoaded && g_debNet != nullptr) return true;
    if (sg_deblur_load_cfg(param, bin, false)) return true;
    g_phase = "load deblur";
    LOGI("deblur: provo il caricamento cpu");
    snprintf(g_debFail, sizeof(g_debFail), "caricamento cpu non riuscito");
    ncnn::Net* net = new ncnn::Net();
    net->opt.use_vulkan_compute = false;
    net->opt.use_fp16_packed = false;
    net->opt.use_fp16_storage = false;
    net->opt.use_fp16_arithmetic = false;
    net->opt.use_int8_storage = false;
    net->opt.use_int8_arithmetic = false;
    const bool loaded = net->load_param(param) == 0 && net->load_model(bin) == 0;
    if (loaded) {
        delete g_debNet;
        g_debNet = net;
        delete g_debBlobAlloc;
        g_debBlobAlloc = nullptr;
        delete g_debStagingAlloc;
        g_debStagingAlloc = nullptr;
        g_debLoaded = true;
        g_debFail[0] = '\0';
        LOGI("modello deblur caricato (cpu)");
        return true;
    }
    LOGE("deblur: caricamento cpu rifiutato da ncnn");
    delete net;
    LOGE("deblur non caricabile in nessuna configurazione: %s", g_debFail);
    return false;
}

// v1.2.21: scarico della Net 4x e dei suoi allocator DEDICATI. Si usa tra
// un tentativo della cascata e l'altro e a fine job (ordine di Ale: la
// memoria torna al telefono SUBITO).
static void sg_up_unload() {
    delete g_upNet;
    g_upNet = nullptr;
    delete g_upBlobAlloc;
    g_upBlobAlloc = nullptr;
    delete g_upStagingAlloc;
    g_upStagingAlloc = nullptr;
    g_loaded = false;
}

// v1.2.21: caricamento del 4x NEL PROCESSO FIGLIO a configurazione ESPLICITA
// (la cascata decide fp32/fp16, qui dentro e' SEMPRE vulkan: REGOLA DI ALE,
// niente CPU). Allocator dedicati come sempre. Qui e' sicuro anche senza
// guardie: un crash ammazza solo il figlio, il padre lo vede con waitpid e
// lo racconta nel log.
static bool sg_up_load_cfg(const char* param, const char* bin, bool vulkan, bool fp16, bool storageFp16) {
    g_phase = "load 4x";
    // v1.2.22: storageFp16 separato dall'aritmetica: la config IBRIDA della
    // cascata tiene i blob in fp16 (picco di memoria dimezzato) ma calcola
    // in fp32 pieno. nome distinto nel log cosi' si vede quale gira.
    char nomeBuf[96];
    if (!vulkan) snprintf(nomeBuf, sizeof(nomeBuf), "cpu");
    else if (fp16) snprintf(nomeBuf, sizeof(nomeBuf), "vulkan+fp16");
    else if (storageFp16) snprintf(nomeBuf, sizeof(nomeBuf), "vulkan+fp32aritm(storage fp16)");
    else snprintf(nomeBuf, sizeof(nomeBuf), "vulkan+fp32");
    const char* nome = nomeBuf;
    LOGI("4x isolato: provo il caricamento %s", nome);
    snprintf(g_upFail, sizeof(g_upFail), "caricamento %s non riuscito", nome);
    ncnn::Net* net = new ncnn::Net();
    net->opt.use_vulkan_compute = vulkan;
    net->opt.use_fp16_packed = storageFp16;   // v1.2.12 diceva "mai fp16": resta
    net->opt.use_fp16_storage = storageFp16;  // una config della cascata, non
    net->opt.use_fp16_arithmetic = fp16;      // la prima ne l'ultima spiaggia
    net->opt.use_int8_storage = false;    // mai int8 (v1.2.7: colori sfasati)
    net->opt.use_int8_arithmetic = false;
    ncnn::VkAllocator* blobAlloc = nullptr;
    ncnn::VkAllocator* stagingAlloc = nullptr;
    if (vulkan) {
        ncnn::VulkanDevice* vkdev = ncnn::get_gpu_device(ncnn::get_default_gpu_index());
        if (vkdev != nullptr) {
            blobAlloc = new ncnn::VkBlobAllocator(vkdev);
            stagingAlloc = new ncnn::VkStagingAllocator(vkdev);
            net->opt.blob_vkallocator = blobAlloc;
            net->opt.workspace_vkallocator = blobAlloc;
            net->opt.staging_vkallocator = stagingAlloc;
        }
    }
    const bool loaded = net->load_param(param) == 0 && net->load_model(bin) == 0;
    if (loaded) {
        sg_up_unload();   // butta la Net del tentativo precedente
        g_upNet = net;
        g_upBlobAlloc = blobAlloc;
        g_upStagingAlloc = stagingAlloc;
        g_loaded = true;
        g_upFail[0] = '\0';
        LOGI("modello 4x caricato nel processo isolato (%s)", nome);
        return true;
    }
    LOGE("4x isolato: caricamento %s rifiutato da ncnn", nome);
    int shown = 0;
    for (const auto& blob : net->blobs()) {
        if (shown++ >= 10) break;
        LOGE("  blob: %s", blob.name.c_str());
    }
    delete net;
    delete blobAlloc;
    delete stagingAlloc;
    return false;
}

// v1.2.20: UPSCALE 4x NEL PROCESSO FIGLIO. Identico all'upscale di sempre
// (stessi tile, stesso prepad, stesso centro-scalato) ma l'uscita e' un
// FILE mmap: il risultato 4x (fino a 256 MB RGBA) non sta nell'arena da
// 24 MB. Il figlio batte il heartbeat nell'arena a OGNI tile.
static bool sg_upscale_pixels_file(const uint8_t* inPix, uint32_t inStride, int w, int h,
                                   int tilesize, int prepad, const char* outPath,
                                   uint32_t outW, uint32_t outH, SgDeblurArena* a) {
    g_phase = "upscale";
    if (!g_loaded || g_upNet == nullptr) {
        LOGE("modello 4x non caricato");
        snprintf(g_upFail, sizeof(g_upFail), "il modello 4x non e' caricato");
        return false;
    }
    if (tilesize < 16) tilesize = 128;
    if (prepad < 0) prepad = 0;
    const int p = prepad;
    g_imgW = w;
    g_imgH = h;
    if ((int) outW != w * 4 || (int) outH != h * 4) {
        LOGE("uscita 4x %ux%u attesa %dx%d", (unsigned) outW, (unsigned) outH, w * 4, h * 4);
        snprintf(g_upFail, sizeof(g_upFail), "dimensioni del risultato 4x sbagliate");
        return false;
    }
    const int fd = open(outPath, O_RDWR | O_CREAT, 0600);
    if (fd < 0) {
        LOGE("4x isolato: open del risultato fallita (%s)", strerror(errno));
        snprintf(g_upFail, sizeof(g_upFail), "non riesco a creare il file del risultato (%s)", strerror(errno));
        return false;
    }
    const size_t outBytes = (size_t) outW * outH * 4u;
    if (ftruncate(fd, (off_t) outBytes) != 0) {
        close(fd);
        LOGE("4x isolato: ftruncate del risultato fallita (%s)", strerror(errno));
        snprintf(g_upFail, sizeof(g_upFail), "non riesco a preparare il file del risultato (%s)", strerror(errno));
        return false;
    }
    void* om = mmap(nullptr, outBytes, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (om == MAP_FAILED) {
        close(fd);
        LOGE("4x isolato: mmap del risultato fallita (%s)", strerror(errno));
        snprintf(g_upFail, sizeof(g_upFail), "non riesco a mappare il file del risultato (%s)", strerror(errno));
        return false;
    }
    uint8_t* outPix = (uint8_t*) om;
    const uint32_t outStride = outW * 4u;
    // buffer RGB dell'immagine con bordo replicato di p pixel (come sempre)
    const int PW = w + 2 * p;
    const int PH = h + 2 * p;
    std::vector<uint8_t> pad((size_t) PW * PH * 3);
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
    LOGI("upscale isolato %dx%d -> %dx%d, %d tile da %d px", w, h, (int) outW, (int) outH, tilesTotal, tilesize);
    // v1.2.23 (bug del 400%): il totale VERO di QUESTA config finisce
    // nell'arena e l'heartbeat riparte da 0: prima il padre divideva i
    // tile della config in corso per il totale della prima (221/63 =
    // 351%). Ora OGNI config riparte da 0% e arriva al SUO 100%.
    __atomic_store_n(&a->heartbeat, 0, __ATOMIC_RELAXED);
    __atomic_store_n(&a->heartbeatTot, (uint32_t) tilesTotal, __ATOMIC_RELAXED);
    bool okAll = true;
    int tilesDone = 0;
    for (int ty = 0; ty < h && okAll; ty += tilesize) {
        const int th = (ty + tilesize <= h) ? tilesize : (h - ty);
        for (int tx = 0; tx < w && okAll; tx += tilesize) {
            const int tw = (tx + tilesize <= w) ? tilesize : (w - tx);
            g_tileX = tx;
            g_tileY = ty;
            ncnn::Mat in = ncnn::Mat::from_pixels_roi(
                pad.data(), ncnn::Mat::PIXEL_RGB, PW, PH, tx, ty, tw + 2 * p, th + 2 * p);
            // v1.2.25 (LA CAUSA RADICE del verde/sfocato): i modelli 4x
            // (nihui realsr, tumuyan2, e UltraSharp stesso) vogliono
            // l'input in [0,1], NON [0,255]: realsr_preproc.comp fa
            // v * 1/255.f e il postproc rimoltiplica per 255. Il percorso
            // deblur lo faceva gia', il 4x no: le attivazioni partivano
            // gonfie di 255x e DF2K/Nomos sputavano spazzatura (verde /
            // sfocata) che passava l'unico check della forma.
            const float norm[3] = {1.0f / 255.0f, 1.0f / 255.0f, 1.0f / 255.0f};
            in.substract_mean_normalize(nullptr, norm);
            ncnn::Mat outm;
            {
                if (g_upNet == nullptr) {
                    LOGE("Net 4x vuota al tile %d,%d", tx, ty);
                    snprintf(g_upFail, sizeof(g_upFail), "la Net del 4x e' stata buttata a meta' lavoro");
                    okAll = false;
                    break;
                }
                ncnn::Extractor ex = g_upNet->create_extractor();
                int inRc = ex.input("data", in);
                int exRc = (inRc == 0) ? ex.extract("output", outm) : -1;
                if (inRc != 0 || exRc != 0) {
                    LOGE("extract fallito al tile %d,%d: inRc=%d exRc=%d", tx, ty, inRc, exRc);
                    // v1.2.21: il rc finisce nel globale per la DIAGNOSI
                    // della cascata (-4 = il driver resetta la GPU)
                    g_upLastRc = (inRc != 0) ? inRc : exRc;
                    snprintf(g_upFail, sizeof(g_upFail),
                             "inferenza del tile %d,%d fallita (rc=%d): ncnn non e' riuscito a calcolare il pezzo di foto",
                             tx, ty, exRc);
                    okAll = false;
                    break;
                }
            }
            const int ow = tw * 4;
            const int oh = th * 4;
            if (outm.w != (tw + 2 * p) * 4 || outm.h != (th + 2 * p) * 4 || outm.c != 3) {
                LOGE("output inatteso %dx%dx%d", outm.w, outm.h, outm.c);
                snprintf(g_upFail, sizeof(g_upFail), "il modello 4x ha risposto con un tile di forma sbagliata");
                okAll = false;
                break;
            }
            // v1.2.25: check di SANITA' dell'output: la forma giusta non
            // basta (DF2K/Nomos sputavano spazzatura VERDE che passava il
            // check della forma). Campiono un pixel ogni 7 su due canali:
            // NaN (v != v) o fuori [-1,2] = spazzatura = config morta, la
            // cascata prova la prossima invece di salvare la foto rovinata.
            {
                bool trash = false;
                for (int y = 0; y < outm.h && !trash; y += 7) {
                    const float* row0 = outm.channel(0).row(y);
                    const float* row2 = outm.channel(2).row(y);
                    for (int x = 0; x < outm.w; x += 7) {
                        const float v0 = row0[x];
                        const float v2 = row2[x];
                        if (v0 != v0 || v2 != v2 || v0 < -1.0f || v0 > 2.0f || v2 < -1.0f || v2 > 2.0f) {
                            trash = true;
                            break;
                        }
                    }
                }
                if (trash) {
                    LOGE("output fuori scala (NaN o fuori [0,1]) al tile %d,%d: config morta", tx, ty);
                    snprintf(g_upFail, sizeof(g_upFail),
                             "il modello 4x ha risposto con valori fuori scala (spazzatura)");
                    okAll = false;
                    break;
                }
            }
            ncnn::Mat center(ow, oh, 3, (size_t) 4);
            // v1.2.25: l'output del modello e' in [0,1] (input normalizzato):
            // lo riporto in [0,255] con clamp, come il postproc dei realsr
            // (v * 255.f). Prima si copiavano i float GREZZI col memcpy.
            for (int c = 0; c < 3; c++) {
                const float* srow = outm.channel(c).row(p * 4) + (size_t) p * 4;
                float* drow = center.channel(c).row(0);
                for (int y = 0; y < oh; y++) {
                    const float* s = srow + (size_t) y * outm.w;
                    float* d = drow + (size_t) y * ow;
                    for (int x = 0; x < ow; x++) {
                        float v = s[x] * 255.0f;
                        d[x] = v < 0.0f ? 0.0f : (v > 255.0f ? 255.0f : v);
                    }
                }
            }
            std::vector<uint8_t> rgba((size_t) ow * oh * 4);
            center.to_pixels(rgba.data(), ncnn::Mat::PIXEL_RGB2RGBA);
            for (int y = 0; y < oh; y++) {
                memcpy(outPix + (size_t) (ty * 4 + y) * outStride + (size_t) tx * 16,
                       rgba.data() + (size_t) y * ow * 4, (size_t) ow * 4);
            }
            tilesDone++;
            __atomic_store_n(&a->heartbeat, (uint32_t) tilesDone, __ATOMIC_RELAXED);
            __atomic_store_n(&a->heartbeatMs, sg_monotonic_ms(), __ATOMIC_RELAXED);
        }
    }
    munmap(om, outBytes);
    close(fd);
    if (okAll) LOGI("upscale isolato completato (%d tile)", tilesDone);
    return okAll;
}

static bool sg_deblur_pixels(const uint8_t* inPix, uint32_t inStride, uint8_t* outPix, uint32_t outStride, int w, int h, int tilesize, int prepad) {
    g_phase = "deblur";
    if (!g_debLoaded || g_debNet == nullptr) {
        LOGE("modello deblur non caricato");
        return false;
    }
    if (tilesize < 16) tilesize = 192;
    if (prepad < 0) prepad = 0;
    const int p = prepad;
    g_imgW = w;
    g_imgH = h;

    // buffer RGB con bordo replicato; SLACK extra per l'arrotondamento dei
    // tile a multipli di 4 (NAFNet: unshuffle x2)
    const int SLACK = 8;
    const int PW = w + 2 * p + SLACK;
    const int PH = h + 2 * p + SLACK;
    std::vector<uint8_t> pad((size_t) PW * PH * 3);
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
    // v1.2.23: anche il deblur scrive il suo totale nell'arena (stessa
    // logica del 4x: il padre non deve fidarsi del suo conteggio)
    if (g_dbAmChild && g_dbArena != nullptr) {
        __atomic_store_n(&g_dbArena->heartbeatTot, (uint32_t) tilesTotal, __ATOMIC_RELAXED);
    }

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
            for (int y = 0; y < th; y++) {
                memcpy(outPix + (size_t) (ty + y) * outStride + (size_t) tx * 4,
                       rgba.data() + (size_t) y * tw * 4, (size_t) tw * 4);
            }
            g_tilesDone++;
            if (g_dbAmChild && g_dbArena != nullptr) {
                __atomic_store_n(&g_dbArena->heartbeat, (uint32_t) g_tilesDone.load(), __ATOMIC_RELAXED);
                // v1.2.20: niente troncamento a 32 bit: con l'uptime oltre
                // 49 giorni il watchdog del padre vedeva un heartbeat
                // "vecchio di settimane" e ammazzava il figlio sano
                __atomic_store_n(&g_dbArena->heartbeatMs, sg_monotonic_ms(), __ATOMIC_RELAXED);
            }
        }
    }

    // v1.2.23 (richiesta di Ale, URLATA: "la pelle e' ROSA, non GIALLA"):
    // NAFNet sposta i colori (la pelle veniva fuori gialla). BLINDATURA:
    // per OGNI pixel tengo la CROMA dell'ORIGINALE e prendo SOLO la
    // LUMINANZA dal risultato del deblur: out = orig + (luma(deblur) -
    // luma(orig)). Lo sfocato se ne va con la luminanza, ma il COLORE
    // resta quello della foto di partenza, garantito per costruzione.
    if (okAll) {
        for (int y = 0; y < h; y++) {
            const uint8_t* orow = inPix + (size_t) y * inStride;
            uint8_t* drow = outPix + (size_t) y * outStride;
            for (int x = 0; x < w; x++) {
                const int r = orow[x * 4];
                const int g = orow[x * 4 + 1];
                const int b = orow[x * 4 + 2];
                const int d = ((drow[x * 4] * 30 + drow[x * 4 + 1] * 59 + drow[x * 4 + 2] * 11) / 100)
                            - ((r * 30 + g * 59 + b * 11) / 100);
                for (int c = 0; c < 3; c++) {
                    int v = orow[x * 4 + c] + d;
                    drow[x * 4 + c] = v < 0 ? 0 : (v > 255 ? 255 : (uint8_t) v);
                }
            }
        }
        LOGI("deblur: colore riportato all'origine (croma dell'originale + luminanza del deblur)");
    }
    if (okAll) LOGI("deblur completato");
    return okAll;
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
// = "clarity" sui solchi/tacchetti). v1.2.23: la saturazione +8% e'
// ANDATA VIA (spingeva la pelle al giallo) e il raggio fine e' dimezzato
// (0.55 -> 0.25: niente piu' effetto plastica). Lavora in-place sul
// bitmap 4X gia' pronto.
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
    // v1.2.23 (richiesta di Ale: "effetto PLASTICA"): il raggio fine a
    // 0.55 sovra-nitidiva TUTTO e le facce venivano di plastica: dimezzato
    const float AMOUNT_FINE = 0.25f;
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
    // v1.2.23 (richiesta di Ale, URLATA: "la pelle e' ROSA non GIALLA"):
    // il boost di saturazione +8% e' ANDATO VIA: spingeva la pelle al
    // giallo. Il colore ora e' garantito dalla blindatura del deblur
    // (croma dell'origine + luminanza del deblur): il micro-contrasto non
    // tocca i colori, solo il dettaglio.
    AndroidBitmap_unlockPixels(env, bmp);
    LOGI("micro-contrasto completato");
    return JNI_TRUE;
}
