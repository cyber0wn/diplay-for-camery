/* Standalone host: probes the vehicle MFi auth coprocessor through the firmware's own
 * libiPodAuth_dio.so API (dlopen). Runs in-app first; root fallback re-runs as uid 0.
 * Output lines end with "RESULT: ..." so callers can poll a redirect file. */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdio.h>
#include <stdint.h>
#include <string.h>
#include <unistd.h>

typedef int (*init_fn)(void *callback);
typedef int (*read_fn)(void);
typedef int (*terminate_fn)(void);
typedef int (*get_info_fn)(uint32_t *id, uint8_t *v1, uint8_t *v2, uint8_t **serial, uint16_t *serial_len);

static void print_hex(const uint8_t *data, size_t len) {
    for (size_t i = 0; i < len; i++) printf("%02X", data[i]);
    printf("\n");
}

int main(int argc, char **argv) {
    const char *path = argc > 1 ? argv[1] : "/system/lib/libiPodAuth_dio.so";
    printf("uid=%d pid=%d lib=%s\n", getuid(), getpid(), path);
    void *handle = dlopen(path, RTLD_NOW);
    if (!handle) {
        printf("dlopen failed: %s\n", dlerror());
        printf("RESULT: FAILED dlopen\n");
        return 1;
    }
    init_fn auth_init = (init_fn)dlsym(handle, "ipod_auth_initialize");
    read_fn auth_read = (read_fn)dlsym(handle, "ipod_auth_read_cp_info");
    get_info_fn auth_info = (get_info_fn)dlsym(handle, "ipod_auth_get_cp_info");
    terminate_fn auth_term = (terminate_fn)dlsym(handle, "ipod_auth_terminate");
    if (!auth_init || !auth_read || !auth_info) {
        printf("dlsym failed: init=%p read=%p info=%p\n", (void *)auth_init, (void *)auth_read, (void *)auth_info);
        printf("RESULT: FAILED dlsym\n");
        return 1;
    }

    int init_rc = auth_init(NULL);
    printf("ipod_auth_initialize rc=%d\n", init_rc);
    int read_rc = auth_read();
    printf("ipod_auth_read_cp_info rc=%d\n", read_rc);

    uint32_t id = 0;
    uint8_t v1 = 0, v2 = 0;
    uint8_t *serial = NULL;
    uint16_t serial_len = 0;
    int info_rc = auth_info(&id, &v1, &v2, &serial, &serial_len);
    printf("ipod_auth_get_cp_info rc=%d deviceId=0x%08X ver=%u.%u serialLen=%u\n",
           info_rc, id, v1, v2, (unsigned)serial_len);
    if (info_rc == 0 && serial && serial_len > 0 && serial_len <= 64) {
        printf("serial=");
        print_hex(serial, serial_len);
    }

    /* 签名链路符号存在性检查（只 dlsym 不调用——参数形态未逆向，不赌猜）。
     * 全齐 = 芯片具备挑战/签名 API，Phase 2 可接；缺失 = 该固件版本无签名入口。 */
    void *sym_challenge = dlsym(handle, "ipod_auth_challenge_req");
    void *sym_create_sig = dlsym(handle, "ipod_auth_create_signature");
    void *sym_sign = dlsym(handle, "ipod_auth_sign");
    const char *sym_status =
        (sym_challenge && sym_create_sig && sym_sign) ? "all" :
        (sym_challenge || sym_create_sig || sym_sign) ? "partial" : "none";
    printf("sign_symbols challenge_req=%p create_signature=%p sign=%p -> %s\n",
           sym_challenge, sym_create_sig, sym_sign, sym_status);

    if (auth_term) auth_term();
    int ok = (init_rc == 0 || init_rc == 0 /*already-initialized also returns 0*/) &&
             read_rc == 0 && info_rc == 0;
    printf("RESULT: %s (init=%d read=%d info=%d) sign_symbols=%s\n",
           ok ? "CHIP_OK" : "CHIP_FAIL", init_rc, read_rc, info_rc, sym_status);
    return ok ? 0 : 1;
}
