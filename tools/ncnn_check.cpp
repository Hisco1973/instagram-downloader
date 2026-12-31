// v1.2.10: verifica che il modello deblur ncnn prodotto dalla CI si
// possa davvero CARICARE e FAR GIRARE con la stessa versione di ncnn che
// usa l'app (20250503). Nato dal bug della v1.2.9: il modello pnnx faceva
// SIGSEGV dentro ncnn al load (fault 0x1c) sul telefono di Ale, e nessuno
// aveva mai aperto quel file con una ncnn prima di lui. Si usa la build
// linux della STESSA versione: se qui non carica, non finisce nell'APK.
// v1.2.10c: pnnx chiama i blob del grafo a modo suo e l'app cerca in0/out0.
// Il tool scopre i blob input/output LEGGENDO la net caricata (producer e
// consumer di ogni blob, zero supposizioni sul formato del param), li
// RINOMINA a in0/out0 direttamente nel param degli assets e ricarica.
#include <ncnn/net.h>
#include <ncnn/mat.h>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <sstream>
#include <string>
#include <vector>

static void set_opts(ncnn::Net& net) {
    net.opt.use_vulkan_compute = false;   // sul runner non c'e' GPU: carica in CPU
    net.opt.use_fp16_packed = false;
    net.opt.use_fp16_storage = false;     // i pesi fp16 li legge e li converte ncnn
    net.opt.use_fp16_arithmetic = false;
    net.opt.use_int8_storage = false;
    net.opt.use_int8_arithmetic = false;
}

// sostituisce i due token blob con in0/out0 in TUTTE le righe del param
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

    // scopri i blob del grafo: input = consumato ma prodotto da nessun layer
    // (o da un layer Input); output = prodotto ma mai consumato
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

    // l'app cerca in0/out0: rinomina nel param e ricarica tutto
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
