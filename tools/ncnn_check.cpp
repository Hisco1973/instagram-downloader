// v1.2.10: verifica che il modello deblur ncnn prodotto dalla CI si
// possa davvero CARICARE e FAR GIRARE con la stessa versione di ncnn che
// usa l'app (20250503). Nato dal bug della v1.2.9: il modello pnnx faceva
// SIGSEGV dentro ncnn al load (fault 0x1c) sul telefono di Ale, e nessuno
// aveva mai aperto quel file con una ncnn prima di lui. Si usa la build
// linux della STESSA versione: se qui non carica, non finisce nell'APK.
#include <ncnn/net.h>
#include <ncnn/mat.h>
#include <cmath>
#include <cstdio>
#include <cstdlib>

int main(int argc, char** argv) {
    if (argc < 4) {
        fprintf(stderr, "uso: %s param bin tilesize\n", argv[0]);
        return 3;
    }
    const char* paramPath = argv[1];
    const char* binPath = argv[2];
    const int ts = atoi(argv[3]);
    if (ts < 64) {
        fprintf(stderr, "tilesize assurdo: %d\n", ts);
        return 3;
    }

    ncnn::Net net;
    net.opt.use_vulkan_compute = false;   // sul runner non c'e' GPU: carica in CPU
    net.opt.use_fp16_packed = false;
    net.opt.use_fp16_storage = false;     // i pesi fp16 li legge e li converte ncnn
    net.opt.use_fp16_arithmetic = false;
    net.opt.use_int8_storage = false;
    net.opt.use_int8_arithmetic = false;

    if (net.load_param(paramPath) != 0) {
        fprintf(stderr, "VERIFICA FALLITA: load_param non riuscito\n");
        return 1;
    }
    fprintf(stderr, "load_param ok: %d layer, %d blob\n", (int) net.layers().size(), (int) net.blobs().size());
    if (net.load_model(binPath) != 0) {
        fprintf(stderr, "VERIFICA FALLITA: load_model non riuscito\n");
        return 1;
    }
    fprintf(stderr, "load_model ok\n");

    ncnn::Mat in(ts, ts, 3);
    in.fill(0.5f);
    const char* inNames[3] = { "in0", "data", "input" };
    const char* outNames[2] = { "out0", "output" };
    bool done = false;
    for (int i = 0; i < 3 && !done; i++) {
        ncnn::Extractor ex = net.create_extractor();
        if (ex.input(inNames[i], in) != 0) {
            fprintf(stderr, "input(%s) rifiutato\n", inNames[i]);
            continue;
        }
        for (int j = 0; j < 2 && !done; j++) {
            ncnn::Mat out;
            if (ex.extract(outNames[j], out) != 0) {
                fprintf(stderr, "extract(%s) rifiutato\n", outNames[j]);
                continue;
            }
            fprintf(stderr, "forward ok con %s/%s: output %dx%dx%d\n", inNames[i], outNames[j], out.w, out.h, out.c);
            if (out.w != ts || out.h != ts || out.c != 3) {
                fprintf(stderr, "VERIFICA FALLITA: output %dx%dx%d, atteso %dx%dx3\n", out.w, out.h, out.c, ts, ts);
                return 2;
            }
            float mn = 1e9f, mx = -1e9f;
            for (int c = 0; c < out.c; c++) {
                ncnn::Mat ch = out.channel(c);
                const float* d = (const float*) ch.data;
                for (int k = 0; k < out.w * out.h; k++) {
                    const float v = d[k];
                    if (std::isnan(v) || std::isinf(v)) {
                        fprintf(stderr, "VERIFICA FALLITA: NaN/Inf nell'output\n");
                        return 2;
                    }
                    if (v < mn) mn = v;
                    if (v > mx) mx = v;
                }
            }
            fprintf(stderr, "output min=%.4f max=%.4f\n", mn, mx);
            done = true;
        }
    }
    if (!done) {
        fprintf(stderr, "VERIFICA FALLITA: nessuna coppia input/output accettata (in0/data/input -> out0/output)\n");
        return 2;
    }
    fprintf(stderr, "VERIFICA SUPERATA: il modello carica e gira\n");
    return 0;
}
