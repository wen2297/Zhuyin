/* Desktop latency bench for the NeuralModel.kt int8 dot product.
 * Mirrors the Kotlin loop (signed byte multiply-accumulate over dim).
 * This is a desktop x86-64 number, NOT an on-device measurement; it only
 * shows the dim48 -> dim96 scaling of the per-candidate cost.
 * Build/run: gcc -O2 -o /tmp/bench_neural_dot eval/bench_neural_dot.c && /tmp/bench_neural_dot
 */
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

static double bench(int dim, int vocab, long rounds) {
    int8_t *ctx = malloc((size_t)vocab * dim);
    int8_t *cand = malloc((size_t)vocab * dim);
    for (size_t i = 0; i < (size_t)vocab * dim; i++) {
        ctx[i] = (int8_t)((i * 37) % 255 - 127);
        cand[i] = (int8_t)((i * 91) % 255 - 127);
    }
    struct timespec t0, t1;
    clock_gettime(CLOCK_MONOTONIC, &t0);
    long long total = 0;
    for (long r = 0; r < rounds; r++) {
        int pi = (int)((r * 2654435761u) % (unsigned)vocab);
        int ni = (int)(((r + 12345) * 40503u) % (unsigned)vocab);
        const int8_t *p = ctx + (size_t)pi * dim;
        const int8_t *n = cand + (size_t)ni * dim;
        int sum = 0;
        for (int i = 0; i < dim; i++) sum += (int)p[i] * (int)n[i];
        total += sum;
    }
    clock_gettime(CLOCK_MONOTONIC, &t1);
    double elapsed = (t1.tv_sec - t0.tv_sec) + (t1.tv_nsec - t0.tv_nsec) / 1e9;
    printf("dim=%d vocab=%d %.3f us/candidate (desktop C -O2, checksum=%lld)\n",
           dim, vocab, elapsed / rounds * 1e6, total);
    free(ctx); free(cand);
    return elapsed / rounds * 1e6;
}

int main(void) {
    bench(48, 16013, 2000000);
    bench(48, 32658, 2000000);
    bench(96, 32658, 2000000);
    bench(48, 16013, 2000000);
    bench(48, 32658, 2000000);
    bench(96, 32658, 2000000);
    return 0;
}
