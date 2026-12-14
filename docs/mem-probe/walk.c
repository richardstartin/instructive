#include <jni.h>
#include <stdint.h>

struct Node {
    uint64_t value;
    struct Node* next;
};

// A file-backed ELF object. The initializer keeps it in .data instead of .bss.
#define N (1u << 20)
static struct Node pool[N] = {{1, 0}};

JNIEXPORT jlong JNICALL Java_Mixed_walk(JNIEnv* env, jclass type, jint steps) {
    if (!pool[0].next) {
        for (unsigned i = 0; i < N; ++i) {
            pool[i].next = &pool[(i * 1664525u + 1013904223u) & (N - 1)];
            pool[i].value = i;
        }
    }
    struct Node* node = pool;
    for (int i = 0; i < steps; i++) node = node->next;
    return (jlong)node->value;
}
