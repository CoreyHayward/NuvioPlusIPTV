/* Disposable Android emulator memory-pressure fixture, not product code.
 * A shell-owned control file requests 4 MiB units up to 560 MiB. The process
 * does not adjust oom_score_adj or priority, self-terminates after five minutes,
 * and releases pages when the fixture lowers its target or requests exit.
 */
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>
#include <sys/mman.h>
#include <time.h>

#define CHUNK (4UL * 1024UL * 1024UL)
#define MAX_CHUNKS 140
#define CONTROL "/data/local/tmp/nuvio-guide-pressure-target"

int main(void) {
    void *pages[MAX_CHUNKS] = {0};
    int used = 0;
    int target = 0;
    struct timespec start, now;
    if (clock_gettime(CLOCK_MONOTONIC, &start) != 0) return 2;
    setvbuf(stdout, NULL, _IOLBF, 0);
    const long page = sysconf(_SC_PAGESIZE);
    if (page <= 0) return 2;
    for (;;) {
        if (clock_gettime(CLOCK_MONOTONIC, &now) != 0 || now.tv_sec - start.tv_sec >= 300) break;
        FILE *f = fopen(CONTROL, "r");
        if (f) {
            int value = 0;
            if (fscanf(f, "%d", &value) == 1) target = value;
            fclose(f);
        }
        if (target < 0) break;
        if (target > MAX_CHUNKS * 4) target = MAX_CHUNKS * 4;
        int desired = target / 4;
        if (desired != used) {
            while (used > desired) munmap(pages[--used], CHUNK);
            while (used < desired) {
                void *p = mmap(NULL, CHUNK, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
                if (p == MAP_FAILED) { perror("mmap"); break; }
                volatile unsigned char *bytes = p;
                for (size_t i = 0; i < CHUNK; i += (size_t)page) bytes[i] = (unsigned char)(used + 1);
                pages[used++] = p;
            }
            printf("requestedMiB=%d allocatedMiB=%d elapsedSec=%ld\n", target, used * 4, now.tv_sec - start.tv_sec);
        }
        usleep(200000);
    }
    while (used > 0) munmap(pages[--used], CHUNK);
    puts("guest load released");
    return 0;
}
