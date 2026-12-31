// v1.2.10: verifica che il modello deblur ncnn prodotto dalla CI si
// possa davvero CARICARE e FAR GIRARE con la stessa versione di ncnn che
// usa l'app (20250503). Nato dal bug della v1.2.9: il modello pnnx faceva
// SIGSEGV dentro ncnn al load (fault 0x1c) sul telefono di Ale, e nessuno
// aveva mai aperto quel file con una ncnn prima di lui. Si usa la build
// linux della STESSA versione: se qui non carica, non finisce nell'APK.
// v1.2.10c: scopre i blob input/output leggendo producer/consumer dei blob
// della net caricata e li rinomina a in0/out0 nel param degli assets.
// v1.2.10e: forward PROGRESSIVO blob per blob con GUARDIA ANTICRASH
// (sigsetjmp/siglongjmp, la stessa tecnica dell'app).
// v1.2.10f: diagnostica completa: testa del param, ogni blob estratto con
// il suo producer e le sue dimensioni, e righe del param intorno al layer
// che fallisce o crasha.
#include <ncnn/net.h>
#include <ncnn/mat.h>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <csetjmp>
#include <csignal>
#include <fstream>
#include <sstream>
#include <string>
#include <vector>

static sigjmp_buf g_jmp;
static volatile sig_atomic_t g_guard = 0;

static void crash_handler(int sig) {
    if (g_guard) {
        g_guard = 0;
        siglongjmp(g_jmp, 1);
    }
    signal(sig, SIG_DFL);
    raise(sig);
}

static void set_opts(ncnn::Net& net) {
    net.opt.use_vulkan_compute = false;   // sul runner non c'e' GPU: carica in CPU
    net.opt.use_fp16_packed = false;
    net.opt.use_fp16_storage = false;     // i pesi fp16 li legge e li converte ncnn
    net.opt.use_fp16_arithmetic = false;
    net.opt.use_int8_storage = false;
    net.opt.use_int8_arithmetic = false;
}

static bool rename_tokens(const char* path, const std::string& from_in, const std::string& from_out) {
    std::ifstream in(path);
    if (!in) {
        fprintf(stderr, "non riesco ad aprire il param: %s\n", path);
        return false;
    }
    std::ostringstream out;
    std::string line;
    bool changed = false;
    while (std::getline(in, line)) {
        if (!line.empty() && line[line.size() - 1] == '\r') line.erase(line.size() - 1);
        std::istringstream ls(line);
        std::string tok;
        std::string rebuilt;
        while (ls >> tok) {
            if (tok == from_in) { tok = "in0"; changed = true; }
            else if (tok == from_out) { tok = "out0"; changed = true; }
            if (!rebuilt.empty()) rebuilt += ' ';
            rebuilt += tok;
        }
        out << rebuilt << "\n";
    }
    in.close();
    if (changed) {
        std::ofstream of(path, std::ios::trunc);
        if (!of) {
            fprintf(stderr, "non riesco a scrivere il param: %s\n", path);
            return false;
        }
        of << out.str();
    }
    return true;
}

static void print_param_head(const char* path, int n) {
    std::ifstream in(path);
    if (!in) return;
    std::string line;
    int k = 0;
    fprintf(stderr, "== prime %d righe del param ==\n", n);
    while (k < n && std::getline(in, line)) {
        fprintf(stderr, "P%02d| %s\n", k, line.c_str());
        k++;
    }
}

static void print_param_around(const char* path, const std::string& layer_name, int before, int after) {
    std::ifstream in(path);
    if (!in) return;
    std::vector<std::string> lines;
    std::string line;
    while (std::getline(in, line))
        lines.push_back(line);
    int at = -1;
    for (size_t i = 0; i < lines.size(); i++) {
        std::istringstream ls(lines[i]);
        std::string t1;
        std::string t2;
        ls >> t1 >> t2;
        if (t2 == layer_name) {
            at = (int) i;
            break;
        }
    }
    if (at < 0) {
        fprintf(stderr, "riga param non trovata per il layer %s\n", layer_name.c_str());
        return;
    }
    fprintf(stderr, "== righe del param intorno al layer %s (riga %d) ==\n", layer_name.c_str(), at);
    for (int j = at - before; j <= at + after; j++) {
        if (j >= 0 && j < (int) lines.size())
            fprintf(stderr, "P%02d| %s\n", j, lines[j].c_str());
    }
}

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

    signal(SIGSEGV, crash_handler);
    signal(SIGBUS, crash_handler);
    signal(SIGABRT, crash_handler);
    signal(SIGFPE, crash_handler);

    ncnn::Net net;
    set_opts(net);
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
    print_param_head(paramPath, 30);

    std::vector<std::string> inCand;
    std::vector<std::string> outCand;
    {
        const std::vector<ncnn::Blob>& blobs = net.blobs();
        const std::vector<ncnn::Layer*>& layers = net.layers();
        for (size_t i = 0; i < blobs.size(); i++) {
            const ncnn::Blob& b = blobs[i];
            bool from_input_layer = false;
            if (b.producer >= 0 && b.producer < (int) layers.size())
                from_input_layer = layers[b.producer]->type == std::string("Input");
            if (b.consumer >= 0 && (b.producer < 0 || from_input_layer))
                inCand.push_back(b.name);
            if (b.producer >= 0 && b.consumer < 0)
                outCand.push_back(b.name);
        }
    }
    for (size_t i = 0; i < inCand.size(); i++)
        fprintf(stderr, "candidato blob input: %s\n", inCand[i].c_str());
    for (size_t i = 0; i < outCand.size(); i++)
        fprintf(stderr, "candidato blob output: %s\n", outCand[i].c_str());
    if (inCand.size() != 1 || outCand.size() != 1) {
        fprintf(stderr, "VERIFICA FALLITA: mi aspettavo 1 blob input e 1 blob output\n");
        return 2;
    }
    const std::string inName = inCand[0];
    const std::string outName = outCand[0];
    fprintf(stderr, "blob grafo: input %s, output %s\n", inName.c_str(), outName.c_str());

    if (inName != "in0" || outName != "out0") {
        fprintf(stderr, "rinomino i blob nel param: %s -> in0, %s -> out0\n", inName.c_str(), outName.c_str());
        if (!rename_tokens(paramPath, inName, outName)) {
            fprintf(stderr, "VERIFICA FALLITA: rinomina blob non riuscita\n");
            return 1;
        }
        net.clear();
        set_opts(net);
        if (net.load_param(paramPath) != 0 || net.load_model(binPath) != 0) {
            fprintf(stderr, "VERIFICA FALLITA: ricarico dopo rinomina non riuscito\n");
            return 1;
        }
        fprintf(stderr, "ricarico ok dopo rinomina\n");
    }

    ncnn::Mat in(ts, ts, 3);
    in.fill(0.5f);
    ncnn::Extractor ex = net.create_extractor();
    if (ex.input("in0", in) != 0) {
        fprintf(stderr, "VERIFICA FALLITA: input(in0) rifiutato\n");
        return 2;
    }

    std::string fail_blob;
    std::string fail_type;
    std::string fail_name;
    std::string ok_name;
    std::string ok_type;
    std::string ok_prod_name;
    int ok_w = 0;
    int ok_h = 0;
    int ok_c = 0;
    {
        const std::vector<ncnn::Blob>& blobs = net.blobs();
        const std::vector<ncnn::Layer*>& layers = net.layers();
        for (size_t i = 0; i < blobs.size(); i++) {
            ncnn::Mat m;
            bool crashed = false;
            std::string ptype = "?";
            std::string pname = "?";
            if (blobs[i].producer >= 0 && blobs[i].producer < (int) layers.size()) {
                ptype = layers[blobs[i].producer]->type;
                pname = layers[blobs[i].producer]->name;
            }
            if (sigsetjmp(g_jmp, 1) == 0) {
                g_guard = 1;
                const int r = ex.extract(blobs[i].name.c_str(), m);
                g_guard = 0;
                if (r != 0) {
                    fail_blob = blobs[i].name;
                    fail_type = ptype;
                    fail_name = pname;
                    break;
                }
            } else {
                crashed = true;
                fail_blob = blobs[i].name;
                fail_type = ptype;
                fail_name = pname;
            }
            if (crashed) {
                fprintf(stderr, "CRASH NATIVO durante il forward del blob %s (layer %s %s)\n", fail_blob.c_str(), fail_type.c_str(), fail_name.c_str());
                fprintf(stderr, "ultimo blob ok: %s (layer %s %s) %dx%dx%d\n", ok_name.c_str(), ok_type.c_str(), ok_prod_name.c_str(), ok_w, ok_h, ok_c);
                print_param_around(paramPath, fail_name, 12, 4);
                return 2;
            }
            fprintf(stderr, "blob %d (%s %s) %dx%dx%d\n", (int) i, ptype.c_str(), pname.c_str(), m.w, m.h, m.c);
            ok_name = blobs[i].name;
            ok_type = ptype;
            ok_prod_name = pname;
            ok_w = m.w;
            ok_h = m.h;
            ok_c = m.c;
        }
    }
    if (!fail_blob.empty()) {
        fprintf(stderr, "VERIFICA FALLITA: il forward si ferma al blob %s (layer %s %s)\n", fail_blob.c_str(), fail_type.c_str(), fail_name.c_str());
        fprintf(stderr, "ultimo blob ok: %s (layer %s %s) %dx%dx%d\n", ok_name.c_str(), ok_type.c_str(), ok_prod_name.c_str(), ok_w, ok_h, ok_c);
        print_param_around(paramPath, fail_name, 12, 4);
        return 2;
    }
    fprintf(stderr, "forward completo: tutti i %d blob estratti\n", (int) net.blobs().size());

    ncnn::Mat out;
    if (ex.extract("out0", out) != 0) {
        fprintf(stderr, "VERIFICA FALLITA: extract(out0) rifiutato\n");
        return 2;
    }
    fprintf(stderr, "forward ok con in0/out0: output %dx%dx%d\n", out.w, out.h, out.c);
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
    fprintf(stderr, "VERIFICA SUPERATA: il modello carica e gira\n");
    return 0;
}
