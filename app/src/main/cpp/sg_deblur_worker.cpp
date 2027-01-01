// v1.2.18 (ristampa): WORKER DEL DEBLUR, processo isolato VERO.
//
// Perche' esiste: il deblur NAFNet avvelenava il Vulkan del processo app
// e il 4x moriva al primo tile (matrice v1.2.11-v1.2.17). La prima
// versione del processo isolato era un fork NUDO del processo app: nel
// log del 01/01/2027 (ore 14:52 e 14:54) quel figlio si impallava per
// sempre dentro il caricamento NAFNet ("provo il caricamento
// vulkan+fp32" e poi piu' niente, nemmeno il banner del driver): il
// fork eredita binder/ART/thread dell'app e il driver Adreno si blocca.
// Questo file e' un ESECUTIVO intero: il padre fa fork+execv, il
// processo che gira qui e' nuovo di zecca (come un tool ncnn da riga
// di comando) e il suo Vulkan parte pulito.
//
// Il resto del motore (arena, caricamento NAFNet, tile, heartbeat,
// autocura) e' tutto in sg_upscale.cpp, incluso qui sotto: UNA sola
// copia del codice, zero divergenze.
#include <cstdlib>
#include <unistd.h>
#include <signal.h>
#include <sys/mman.h>

#include "sg_upscale.cpp"

// argv dal padre (sg_upscale.cpp, nativeInitDeblurServer):
//   [1] fd del campanello (pipe, il padre scrive 1 byte per job)
//   [2] fd del memfd dell'arena condivisa
//   [3] byte totali dell'arena
//   [4] fd della pipe di conferma (il worker scrive "R" appena e' vivo)
int main(int argc, char** argv) {
    if (argc < 5) _exit(64);
    signal(SIGPIPE, SIG_IGN);   // mai morire per una pipe chiusa
    const int doorbellFd = atoi(argv[1]);
    const int arenaFd = atoi(argv[2]);
    const unsigned long long arenaBytes = strtoull(argv[3], nullptr, 10);
    const int ackFd = atoi(argv[4]);
    void* map = mmap(nullptr, (size_t) arenaBytes, PROT_READ | PROT_WRITE, MAP_SHARED, arenaFd, 0);
    if (map == MAP_FAILED) {
        if (ackFd >= 0) { uint8_t e = 'E'; ssize_t ign = write(ackFd, &e, 1); (void) ign; }
        _exit(65);
    }
    g_dbArena = (SgDeblurArena*) map;
    if ((uint32_t) __atomic_load_n(&g_dbArena->magic, __ATOMIC_RELAXED) != (uint32_t) SG_DB_MAGIC) {
        if (ackFd >= 0) { uint8_t e = 'M'; ssize_t ign = write(ackFd, &e, 1); (void) ign; }
        _exit(66);
    }
    g_dbArenaIn = (uint8_t*) map + 4096;
    g_dbArenaOut = (uint8_t*) map + 4096 + SG_DB_IN_BYTES;
    g_dbAmChild = true;
    if (ackFd >= 0) {
        uint8_t r = 'R';
        if (write(ackFd, &r, 1) != 1) _exit(67);
        close(ackFd);
    }
    // il loop di sempre: dorme sul campanello, per ogni job carica NAFNet
    // sul SUO device Vulkan, deblura a tile battendo il cuore nell'arena,
    // butta Net e allocator e torna a dormire (sg_upscale.cpp)
    sg_deblur_child_loop(doorbellFd);
    _exit(0);
}
