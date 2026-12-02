#include <jni.h>
#include <stdint.h>
#include <stdarg.h>
#include <string.h>
#include <math.h>
#include <stdlib.h>
#include <stdio.h>
#include <ctype.h>
#include <errno.h>
#include <time.h>
#include <unistd.h>
#include <sys/types.h>
#include <sys/time.h>
#include <sys/socket.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <arpa/inet.h>
#include <gutenprint/gutenprint.h>

#define BJNP_PORT 8611
#define MAX_VALUES 64
#define MSG_CAP 24576

typedef struct { char *data; size_t len; } msg_t;

static void msg_add(msg_t *m, const char *fmt, ...) {
    va_list ap;
    if (!m->data || m->len >= MSG_CAP - 1) return;
    va_start(ap, fmt);
    int n = vsnprintf(m->data + m->len, MSG_CAP - m->len, fmt, ap);
    va_end(ap);
    if (n > 0) {
        m->len += (size_t)n;
        if (m->len > MSG_CAP - 1) m->len = MSG_CAP - 1;
    }
}

static void gp_errfunc(void *data, const char *buffer, size_t bytes) {
    msg_t *m = (msg_t *)data;
    if (m && buffer && bytes > 0) msg_add(m, "[gutenprint] %.*s", (int)bytes, buffer);
}

#define BJNP_DEV_PRINTER   0x01
#define BJNP_CMD_JOB_DET   0x10
#define BJNP_CMD_CLOSE     0x11
#define BJNP_CMD_TCP_PRINT 0x21

static void bjnp_header(uint8_t *h, uint8_t cmd, uint16_t seq, uint16_t session, uint32_t len) {
    memset(h, 0, 16);
    memcpy(h, "BJNP", 4);
    *(h + 4) = BJNP_DEV_PRINTER;
    *(h + 5) = cmd;
    *(h + 8) = (uint8_t)(seq >> 8);      *(h + 9) = (uint8_t)(seq & 0xFF);
    *(h + 10) = (uint8_t)(session >> 8); *(h + 11) = (uint8_t)(session & 0xFF);
    *(h + 12) = (uint8_t)(len >> 24);    *(h + 13) = (uint8_t)(len >> 16);
    *(h + 14) = (uint8_t)(len >> 8);     *(h + 15) = (uint8_t)(len & 0xFF);
}

static void set_timeouts(int s, int sec) {
    struct timeval tv; tv.tv_sec = sec; tv.tv_usec = 0;
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
    setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof tv);
}

static void set_timeouts2(int s, int rcv_sec, int snd_sec) {
    struct timeval a; a.tv_sec = rcv_sec; a.tv_usec = 0;
    struct timeval b; b.tv_sec = snd_sec; b.tv_usec = 0;
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &a, sizeof a);
    setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, &b, sizeof b);
}

static long now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long)(ts.tv_sec * 1000L + ts.tv_nsec / 1000000L);
}

static void msg_hex(msg_t *m, const char *label, const uint8_t *b, size_t n) {
    msg_add(m, "%s (%zu байт):", label, n);
    for (size_t i = 0; i < n; i++) {
        if (i % 32 == 0) msg_add(m, "\n  ");
        msg_add(m, "%02x ", b[i]);
    }
    msg_add(m, "\n");
}

static uint16_t bjnp_send_udp_cmd(const struct sockaddr_in *dst, uint8_t cmd, uint16_t session, msg_t *log) {
    int us = socket(AF_INET, SOCK_DGRAM, 0);
    if (us < 0) return session;
    set_timeouts(us, 2);
    uint32_t plen = (cmd == BJNP_CMD_JOB_DET || cmd == BJNP_CMD_CLOSE) ? 392 : 0;
    uint8_t *pkt = (uint8_t *)calloc(16 + plen, 1);
    if (!pkt) { close(us); return session; }
    bjnp_header(pkt, cmd, 1, session, plen);
    if (plen) {
        strncpy((char *)pkt + 16 + 8, "android", 63);
        strncpy((char *)pkt + 16 + 8 + 64, "user", 63);
        strncpy((char *)pkt + 16 + 8 + 128, "MP495DirectPrint", 255);
    }
    if (sendto(us, pkt, 16 + plen, 0, (const struct sockaddr *)dst, sizeof *dst) > 0) {
        uint8_t *resp = (uint8_t *)calloc(128, 1);
        if (resp) {
            ssize_t n = recv(us, resp, 128, 0);
            char lbl[48];
            snprintf(lbl, sizeof lbl, "UDP cmd 0x%02x: ответ принтера", cmd);
            if (n > 0) msg_hex(log, lbl, resp, (size_t)(n > 48 ? 48 : n));
            else msg_add(log, "UDP cmd 0x%02x: ОТВЕТА НЕТ (errno=%d)\n", cmd, errno);
            if (n >= 12 && memcmp(resp, "BJNP", 4) == 0) {
                session = (uint16_t)((*(resp + 10) << 8) | *(resp + 11));
            }
            free(resp);
        }
    } else {
        msg_add(log, "UDP cmd 0x%02x: sendto не удалось (errno=%d)\n", cmd, errno);
    }
    free(pkt);
    close(us);
    return session;
}

typedef struct {
    int sock;
    uint16_t seq;
    uint16_t session;
    int expect_resp;
    int failed;
    size_t total;
    msg_t *msg;
    /* трассировка */
    uint8_t head[512]; size_t head_len;       /* начало потока Canon */
    uint8_t tail[160];  size_t tail_len;       /* конец потока Canon */
    uint8_t resp[3][40]; size_t resp_len[3]; int resp_n; /* первые ответы принтера */
    uint8_t last_resp[40]; size_t last_resp_len;
    int resp_variants;
    int sent_packets, stalled_at, max_ms, max_idx;
    uint8_t *all; size_t all_len, all_cap;   /* весь поток для анализа */
} bjnp_ctx_t;

static int read_exact(int s, uint8_t *buf, size_t n) {
    size_t got = 0;
    while (got < n) {
        ssize_t r = recv(s, buf + got, n - got, 0);
        if (r <= 0) return -1;
        got += (size_t)r;
    }
    return 0;
}

static int send_all(int s, const uint8_t *buf, size_t n) {
    size_t sent = 0;
    while (sent < n) {
        ssize_t r = send(s, buf + sent, n - sent, 0);
        if (r <= 0) return -1;
        sent += (size_t)r;
    }
    return 0;
}

static void bjnp_write(bjnp_ctx_t *c, const uint8_t *data, size_t len) {
    uint8_t *pkt = (uint8_t *)malloc(16 + 4096);
    if (!pkt) { c->failed = 1; return; }
    if (len > 4096) len = 4096;
    bjnp_header(pkt, BJNP_CMD_TCP_PRINT, c->seq++, c->session, (uint32_t)len);
    memcpy(pkt + 16, data, len);
    if (send_all(c->sock, pkt, 16 + len) < 0) {
        free(pkt);
        c->failed = 1;
        msg_add(c->msg, "Ошибка отправки данных на принтер (errno=%d)\n", errno);
        return;
    }
    free(pkt);
    c->total += len;
    c->sent_packets++;
    if (c->expect_resp) {
        uint8_t *rh = (uint8_t *)malloc(16);
        if (!rh) { c->expect_resp = 0; return; }
        long t0 = now_ms();
        if (read_exact(c->sock, rh, 16) < 0) {
            free(rh);
            c->expect_resp = 0;
            c->stalled_at = c->sent_packets;
            msg_add(c->msg, "Принтер не подтвердил пакет №%d за %ld мс (errno=%d). Дальше шлю без подтверждений.\n",
                    c->sent_packets, now_ms() - t0, errno);
            return;
        }
        {
            int waited = (int)(now_ms() - t0);
            if (waited > c->max_ms) { c->max_ms = waited; c->max_idx = c->sent_packets; }
        }
        uint32_t plen = ((uint32_t)*(rh + 12) << 24) | ((uint32_t)*(rh + 13) << 16) | ((uint32_t)*(rh + 14) << 8) | *(rh + 15);
        uint8_t keep[40]; size_t keep_len = 16;
        memset(keep, 0, sizeof keep);
        memcpy(keep, rh, 16);
        free(rh);
        uint8_t *tmp = (uint8_t *)malloc(256);
        while (plen > 0 && tmp) {
            size_t chunk = plen > 256 ? 256 : plen;
            if (read_exact(c->sock, tmp, chunk) < 0) { c->expect_resp = 0; break; }
            if (keep_len < sizeof keep) {
                size_t room = sizeof keep - keep_len;
                size_t take = chunk < room ? chunk : room;
                memcpy(keep + keep_len, tmp, take);
                keep_len += take;
            }
            plen -= (uint32_t)chunk;
        }
        free(tmp);
        if (c->resp_n < 3) { memcpy(c->resp[c->resp_n], keep, keep_len); c->resp_len[c->resp_n] = keep_len; }
        if (c->resp_n > 0 && (keep_len != c->resp_len[0] || memcmp(keep, c->resp[0], keep_len) != 0)) c->resp_variants++;
        c->resp_n++;
        memcpy(c->last_resp, keep, keep_len); c->last_resp_len = keep_len;
    }
}

static void scan_stream(msg_t *m, const uint8_t *b, size_t n) {
    int xml = 0, bjl = 0;
    msg_add(m, "Весь поток Canon: %zu байт\n", n);
    for (size_t i = 0; i + 8 < n; i++) {
        if (bjl < 6 && memcmp(b + i, "BJLSTART", 8) == 0) {
            char t[130]; size_t k = 0;
            for (size_t j = 0; j < 120 && i + j < n; j++) { uint8_t ch = b[i + j]; t[k++] = (ch >= 32 && ch < 127) ? (char)ch : '|'; }
            t[k] = 0; bjl++;
            msg_add(m, "BJLSTART @%zu: %s\n", i, t);
        }
        if (xml < 6 && b[i] == '<' && memcmp(b + i, "<cmd", 4) == 0) {
            char t[460]; size_t k = 0;
            for (size_t j = 0; j < 440 && i + j < n; j++) {
                uint8_t ch = b[i + j]; t[k++] = (ch >= 32 && ch < 127) ? (char)ch : '.';
                if (k >= 6 && memcmp(t + k - 6, "</cmd>", 6) == 0) break;
            }
            t[k] = 0; xml++;
            msg_add(m, "XML @%zu: %s\n", i, t);
        }
    }
    if (!xml) msg_add(m, "XML-команд (<cmd ...>) в потоке НЕТ\n");
}

static uint8_t *g_stream = NULL;
static size_t g_stream_len = 0;

static void gp_outfunc(void *data, const char *buffer, size_t bytes) {
    bjnp_ctx_t *c = (bjnp_ctx_t *)data;
    size_t off = 0;
    const uint8_t *b = (const uint8_t *)buffer;
    if (c->all_len + bytes <= (size_t)64 * 1024 * 1024) {
        if (c->all_len + bytes > c->all_cap) {
            size_t ncap = c->all_cap ? c->all_cap * 2 : (size_t)1 << 20;
            while (ncap < c->all_len + bytes) ncap *= 2;
            uint8_t *nb = (uint8_t *)realloc(c->all, ncap);
            if (nb) { c->all = nb; c->all_cap = ncap; }
        }
        if (c->all && c->all_len + bytes <= c->all_cap) { memcpy(c->all + c->all_len, b, bytes); c->all_len += bytes; }
    }
    if (c->head_len < sizeof c->head) {
        size_t take = sizeof c->head - c->head_len;
        if (take > bytes) take = bytes;
        memcpy(c->head + c->head_len, b, take);
        c->head_len += take;
    }
    if (bytes >= sizeof c->tail) {
        memcpy(c->tail, b + bytes - sizeof c->tail, sizeof c->tail);
        c->tail_len = sizeof c->tail;
    } else {
        size_t keep = c->tail_len + bytes > sizeof c->tail ? sizeof c->tail - bytes : c->tail_len;
        if (keep < c->tail_len) memmove(c->tail, c->tail + (c->tail_len - keep), keep);
        memcpy(c->tail + keep, b, bytes);
        c->tail_len = keep + bytes;
    }
    if (c->sock < 0) return;
    while (off < bytes && !c->failed) {
        size_t n = bytes - off > 4096 ? 4096 : bytes - off;
        bjnp_write(c, b + off, n);
        off += n;
    }
}

typedef struct {
    const uint8_t *rgba;
    int width, height;
    int black_only;
    int stride, x0, y0;   /* обрезка листа по области печати принтера */
} image_ctx_t;

static void img_init(stp_image_t *i) { (void)i; }
static void img_reset(stp_image_t *i) { (void)i; }
static void img_conclude(stp_image_t *i) { (void)i; }
static int img_width(stp_image_t *i) { return ((image_ctx_t *)i->rep)->width; }
static int img_height(stp_image_t *i) { return ((image_ctx_t *)i->rep)->height; }
static const char *img_appname(stp_image_t *i) { (void)i; return "MP495DirectPrint"; }

static stp_image_status_t img_get_row(stp_image_t *image, unsigned char *data, size_t byte_limit, int row) {
    image_ctx_t *c = (image_ctx_t *)image->rep;
    (void)byte_limit;
    if (row < 0 || row >= c->height) return STP_IMAGE_STATUS_ABORT;
    const uint8_t *src = c->rgba + ((size_t)(row + c->y0) * (size_t)c->stride + (size_t)c->x0) * 4;
    for (int x = 0; x < c->width; x++) {
        uint8_t r = *(src + x * 4), g = *(src + x * 4 + 1), b = *(src + x * 4 + 2);
        if (c->black_only) {
            /* InputImageType=Grayscale -> ровно 1 байт на пиксель */
            *(data + x) = (uint8_t)(0.2126f * r + 0.7152f * g + 0.0722f * b + 0.5f);
        } else {
            *(data + x * 3) = r; *(data + x * 3 + 1) = g; *(data + x * 3 + 2) = b;
        }
    }
    return STP_IMAGE_STATUS_OK;
}

typedef struct {
    int n;
    char *name;
    char *text;
} values_t;

static void values_init(values_t *v) {
    v->n = 0;
    v->name = (char *)calloc(MAX_VALUES * 64, 1);
    v->text = (char *)calloc(MAX_VALUES * 96, 1);
}

static void values_free(values_t *v) {
    free(v->name);
    free(v->text);
}

static const char *val_name(const values_t *v, int i) { return v->name + i * 64; }
static const char *val_text(const values_t *v, int i) { return v->text + i * 96; }

static void get_values(const stp_vars_t *v, const char *param, values_t *out) {
    stp_parameter_t desc;
    out->n = 0;
    stp_describe_parameter(v, param, &desc);
    if (desc.p_type == STP_PARAMETER_TYPE_STRING_LIST && desc.bounds.str) {
        int count = (int)stp_string_list_count(desc.bounds.str);
        for (int i = 0; i < count && out->n < MAX_VALUES; i++) {
            const stp_param_string_t *p = stp_string_list_param(desc.bounds.str, (size_t)i);
            if (!p) continue;
            snprintf(out->name + out->n * 64, 64, "%s", p->name ? p->name : "");
            snprintf(out->text + out->n * 96, 96, "%s", p->text ? p->text : "");
            out->n++;
        }
    }
    stp_parameter_description_destroy(&desc);
}

static int ci_contains(const char *hay, const char *needle) {
    size_t nl = strlen(needle);
    if (nl == 0) return 1;
    for (; *hay; hay++) {
        size_t i = 0;
        while (i < nl && *(hay + i) && tolower((unsigned char)*(hay + i)) == tolower((unsigned char)*(needle + i))) i++;
        if (i == nl) return 1;
    }
    return 0;
}

static int find_value(const values_t *vals, const char *needle, const char *exclude) {
    for (int i = 0; i < vals->n; i++) {
        int hit = ci_contains(val_name(vals, i), needle) || ci_contains(val_text(vals, i), needle);
        if (!hit) continue;
        if (exclude && (ci_contains(val_name(vals, i), exclude) || ci_contains(val_text(vals, i), exclude))) continue;
        return i;
    }
    return -1;
}

static int find_exact(const values_t *vals, const char *name) {
    for (int i = 0; i < vals->n; i++) if (strcmp(val_name(vals, i), name) == 0) return i;
    return -1;
}

static void dump_values(msg_t *m, const stp_vars_t *v, const char *param) {
    values_t vals;
    values_init(&vals);
    get_values(v, param, &vals);
    msg_add(m, "%s (%d):", param, vals.n);
    for (int i = 0; i < vals.n; i++) msg_add(m, " %s", val_name(&vals, i));
    msg_add(m, "\n");
    values_free(&vals);
}

static int pick_resolution(const values_t *vals, const char *quality, int black_only) {
    int best = -1, bestv = 0, best_mono = 0;
    for (int i = 0; i < vals->n; i++) {
        const char *nm = val_name(vals, i);
        int dpi = atoi(nm);
        if (dpi <= 0) continue;
        int is_mono = ci_contains(nm, "mono");
        if (ci_contains(nm, "tshirt") || ci_contains(nm, "photo")) continue;

        if (best < 0) { best = i; bestv = dpi; best_mono = is_mono; continue; }

        int better = 0;
        if (strcmp(quality, "draft") == 0) {
            if (dpi < bestv) better = 1;
            else if (dpi == bestv && black_only && is_mono && !best_mono) better = 1;
        } else if (strcmp(quality, "high") == 0) {
            int cand_ok = dpi <= 1200, cur_ok = bestv <= 1200;
            if ((cand_ok && !cur_ok) || (cand_ok == cur_ok && dpi > bestv)) better = 1;
            else if (dpi == bestv && black_only && is_mono && !best_mono) better = 1;
        } else {
            int diff_new = abs(dpi - 600), diff_old = abs(bestv - 600);
            if (diff_new < diff_old) better = 1;
            else if (diff_new == diff_old && black_only && is_mono && !best_mono) better = 1;
        }
        if (better) { best = i; bestv = dpi; best_mono = is_mono; }
    }
    return best;
}

/* MP495: *mono = только чёрный, *photo = фотобумага, остальные = цвет на обычной бумаге */
static int pick_resolution_named(const values_t *vals, int black, int glossy, const char *quality) {
    static const char *const color_plain[3] = { "300x300dpi_draft", "600x600dpi", "600x600dpi_high" };
    static const char *const color_photo[3] = { "600x600dpi_photodraft", "600x600dpi_photo", "600x600dpi_photohigh" };
    static const char *const black_only[3]  = { "300x300dpi_draftmono", "600x600dpi_mono", "600x600dpi_highmono" };
    int q = strcmp(quality, "draft") == 0 ? 0 : (strcmp(quality, "high") == 0 ? 2 : 1);
    return find_exact(vals, black ? black_only[q] : (glossy ? color_photo[q] : color_plain[q]));
}

static const stp_printer_t *find_printer(msg_t *m) {
    const stp_printer_t *p = stp_get_printer_by_driver("bjc-MULTIPASS-MP495");
    if (p) { msg_add(m, "Драйвер: bjc-MULTIPASS-MP495\n"); return p; }
    int count = stp_printer_model_count();
    for (int i = 0; i < count; i++) {
        const stp_printer_t *cand = stp_get_printer_by_index(i);
        if (!cand) continue;
        const char *ln = stp_printer_get_long_name(cand);
        const char *dr = stp_printer_get_driver(cand);
        if ((ln && ci_contains(ln, "MP495")) || (dr && ci_contains(dr, "mp495"))) {
            msg_add(m, "Драйвер: %s (%s)\n", dr ? dr : "?", ln ? ln : "?");
            return cand;
        }
    }
    return NULL;
}

static jstring jstr(JNIEnv *env, const char *s) { return (*env)->NewStringUTF(env, s); }

JNIEXPORT jstring JNICALL
Java_com_custom_mp495print_MainActivity_nativeInfo(JNIEnv *env, jobject thiz, jstring j_xml_dir) {
    (void)thiz;
    msg_t m; m.len = 0; m.data = (char *)calloc(MSG_CAP, 1);
    const char *xml_dir = (*env)->GetStringUTFChars(env, j_xml_dir, 0);
    setenv("STP_DATA_PATH", xml_dir, 1);
    stp_init();
    msg_add(&m, "Gutenprint %s, XML: %s\n", stp_get_version(), xml_dir);
    int count = stp_printer_model_count();
    msg_add(&m, "Моделей принтеров в базе: %d\n", count);
    const stp_printer_t *p = find_printer(&m);
    if (!p) {
        msg_add(&m, "MP495 в базе Gutenprint НЕ найден.\n");
    } else {
        stp_vars_t *v = stp_vars_create_copy(stp_printer_get_defaults(p));
        stp_set_errfunc(v, gp_errfunc);
        stp_set_errdata(v, &m);
        stp_set_printer_defaults(v, p);
    stp_set_string_parameter(v, "InputSlot", "Auto");
    stp_set_string_parameter(v, "DitherAlgorithm", "None");
    stp_set_string_parameter(v, "ColorCorrection", "None");
    stp_set_string_parameter(v, "Orientation", "Portrait");
    stp_set_dimension_parameter(v, "CDInnerRadius", 0);
        dump_values(&m, v, "PageSize");
        dump_values(&m, v, "MediaType");
        dump_values(&m, v, "Resolution");
        dump_values(&m, v, "PrintingMode");
        dump_values(&m, v, "InkType");
        stp_vars_destroy(v);
    }
    (*env)->ReleaseStringUTFChars(env, j_xml_dir, xml_dir);
    jstring res = jstr(env, m.data);
    free(m.data);
    return res;
}

JNIEXPORT jstring JNICALL
Java_com_custom_mp495print_MainActivity_nativePrintPage(JNIEnv *env, jobject thiz, jstring j_ip,
        jbyteArray j_rgba, jint width, jint height, jboolean black_only,
        jstring j_quality, jstring j_media, jstring j_xml_dir) {
    (void)thiz;
    msg_t m; m.len = 0; m.data = (char *)calloc(MSG_CAP, 1);
    int ok = 0;
    int sock = -1;
    stp_vars_t *v = NULL;
    values_t vals, pm, ink;
    values_init(&vals); values_init(&pm); values_init(&ink);

    const char *ip = (*env)->GetStringUTFChars(env, j_ip, 0);
    const char *quality_raw = (*env)->GetStringUTFChars(env, j_quality, 0);
    char quality[32];
    snprintf(quality, sizeof quality, "%s", quality_raw);
    int whitescale = 0, fullbleed = 0;
    { char *bar = strchr(quality, '|'); if (bar) { whitescale = (bar[1] == 'w'); fullbleed = (strchr(bar + 1, 'b') != NULL); *bar = 0; } }
    const char *media = (*env)->GetStringUTFChars(env, j_media, 0);
    const char *xml_dir = (*env)->GetStringUTFChars(env, j_xml_dir, 0);
    jbyte *rgba = (*env)->GetByteArrayElements(env, j_rgba, NULL);

    if (!rgba) { msg_add(&m, "Не хватило памяти для страницы\n"); goto done; }
    setenv("STP_DATA_PATH", xml_dir, 1);
    stp_init();

    const stp_printer_t *printer = find_printer(&m);
    if (!printer) { msg_add(&m, "Драйвер MP495 не найден в Gutenprint.\n"); goto done; }

    v = stp_vars_create_copy(stp_printer_get_defaults(printer));
    stp_set_errfunc(v, gp_errfunc);
    stp_set_errdata(v, &m);
    stp_set_printer_defaults(v, printer);    
if (!black_only && fullbleed) {
/* без полей: как драйвер Canon - только цветные чернила. Строим обычный CMYK (600 dpi, как цветной
   "стандарт"), но без чёрной составляющей; K-строки потом выбрасываются в Java. */
stp_set_string_parameter(v, "InputImageType", "RGB");
stp_set_string_parameter(v, "InkType", "CMYK");
stp_set_float_parameter(v, "GCRLower", 0.0);
stp_set_float_parameter(v, "GCRUpper", 0.0);
msg_add(&m, "Без полей: CMYK без чёрного (GCR=0)\n");
} else if (!black_only) {
stp_set_string_parameter(v, "InputImageType", "RGB");
stp_set_string_parameter(v, "InkType", "CMYK");
/* калибровка по захвату драйвера Canon: у Gutenprint слишком много краски, особенно пурпурной */
stp_set_float_parameter(v, "Density", 0.80);
stp_set_float_parameter(v, "Cyan", 0.90);
stp_set_float_parameter(v, "Magenta", 0.60);
stp_set_float_parameter(v, "Yellow", 0.90);
msg_add(&m, "Калибровка цвета: Density=0.80 C=0.90 M=0.60 Y=0.90\n");
}
if (black_only) {
stp_set_string_parameter(v, "DitherAlgorithm", "None");
stp_set_string_parameter(v, "ColorCorrection", "None");
}
stp_set_string_parameter(v, "Orientation", "Portrait");
stp_set_dimension_parameter(v, "CDInnerRadius", 0);


    stp_set_string_parameter(v, "PageSize", "A4");

    get_values(v, "MediaType", &vals);
    int mi = find_value(&vals, strcmp(media, "glossy") == 0 ? "glossy" : "plain", NULL);
    if (mi < 0 && strcmp(media, "glossy") == 0) mi = find_value(&vals, "photo", NULL);
    if (mi >= 0) stp_set_string_parameter(v, "MediaType", val_name(&vals, mi));

        if (black_only) {
        stp_set_string_parameter(v, "InputImageType", whitescale ? "Whitescale" : "Grayscale");
        msg_add(&m, "InputImageType=%s\n", whitescale ? "Whitescale" : "Grayscale");
        stp_set_string_parameter(v, "PrintingMode", "BW");
        stp_set_string_parameter(v, "InkType", "Gray");
    }
        
    get_values(v, "Resolution", &vals);
    int ri = pick_resolution_named(&vals, black_only ? 1 : 0, strcmp(media, "glossy") == 0, quality);
    if (ri < 0) ri = pick_resolution(&vals, quality, black_only ? 1 : 0);
    if (ri >= 0) {
        stp_set_string_parameter(v, "Resolution", val_name(&vals, ri));
        msg_add(&m, "Режим: %s\n", val_name(&vals, ri));
    }

    stp_dimension_t pw = 0, ph = 0, left = 0, right = 0, bottom = 0, top = 0;
    stp_get_media_size(v, &pw, &ph);
    if (pw <= 10 || ph <= 10) { pw = 595; ph = 842; }
    stp_set_page_width(v, pw);
    stp_set_page_height(v, ph);
    if (fullbleed) {
        stp_set_boolean_parameter(v, "FullBleed", 1);
        msg_add(&m, "Без полей: FullBleed=1\n");
    }
    stp_get_imageable_area(v, &left, &right, &bottom, &top);
    stp_dimension_t aw = right - left, ah = bottom - top;
    if (aw <= 10 || ah <= 10) { left = 10; top = 10; aw = pw - 20; ah = ph - 20; }
    if (aw <= 0 || ah <= 0 || width <= 0 || height <= 0) {
        msg_add(&m, "Некорректные размеры страницы (%.0fx%.0f)\n", (double)aw, (double)ah);
        goto done;
    }
    /* Лист из программы уже содержит поля в мм. Печатаем его 1:1: вырезаем из него ровно
       область печати принтера и ставим её на своё место, без масштабирования. */
    int cx0 = 0, cy0 = 0, cw = width, ch = height;
    double asp_img = (double)width / (double)height, asp_page = (double)pw / (double)ph;
    if (fullbleed) {
        /* без полей: растягиваем лист на всю область печати (она чуть больше листа) */
        stp_set_width(v, aw);
        stp_set_height(v, ah);
        stp_set_left(v, left);
        stp_set_top(v, top);
        msg_add(&m, "Без полей: область печати %.1f/%.1f/%.1f/%.1f мм (л/в/п/н)\n",
                left * 25.4 / 72, top * 25.4 / 72, (pw - right) * 25.4 / 72, (ph - bottom) * 25.4 / 72);
    } else if (fabs(asp_img - asp_page) / asp_page < 0.02) {
        cx0 = (int)(left / pw * width + 0.5);
        cy0 = (int)(top / ph * height + 0.5);
        int cx1 = (int)(right / pw * width + 0.5), cy1 = (int)(bottom / ph * height + 0.5);
        if (cx0 < 0) cx0 = 0;
        if (cy0 < 0) cy0 = 0;
        if (cx1 > width) cx1 = width;
        if (cy1 > height) cy1 = height;
        cw = cx1 - cx0; ch = cy1 - cy0;
        stp_set_width(v, aw);
        stp_set_height(v, ah);
        stp_set_left(v, left);
        stp_set_top(v, top);
        msg_add(&m, "Лист 1:1, область печати %.1f/%.1f/%.1f/%.1f мм (л/в/п/н), вырезка %dx%d с %d,%d\n",
                left * 25.4 / 72, top * 25.4 / 72, (pw - right) * 25.4 / 72, (ph - bottom) * 25.4 / 72, cw, ch, cx0, cy0);
    } else {
        stp_dimension_t w = aw, h = aw * (double)height / (double)width;
        if (h > ah) { h = ah; w = ah * (double)width / (double)height; }
        stp_set_width(v, w);
        stp_set_height(v, h);
        stp_set_left(v, left + (aw - w) / 2.0);
        stp_set_top(v, top + (ah - h) / 2.0);
    }

    int offline = (ip[0] == 0);   /* пустой IP: только сформировать поток в памяти */
    struct sockaddr_in addr;
    memset(&addr, 0, sizeof addr);
    uint16_t session = 0;
    if (!offline) {
    addr.sin_family = AF_INET;
    addr.sin_port = htons(BJNP_PORT);
    if (inet_pton(AF_INET, ip, &addr.sin_addr) != 1) { msg_add(&m, "Неверный IP: %s\n", ip); goto done; }

    session = bjnp_send_udp_cmd(&addr, BJNP_CMD_JOB_DET, 0, &m);
    msg_add(&m, "session id = %u\n", (unsigned)session);

    sock = socket(AF_INET, SOCK_STREAM, 0);
    if (sock < 0) { msg_add(&m, "Не удалось создать сокет\n"); goto done; }
    set_timeouts(sock, 8);
    int one = 1;
    setsockopt(sock, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
    if (connect(sock, (struct sockaddr *)&addr, sizeof addr) < 0) {
        msg_add(&m, "Принтер %s недоступен на порту %d (errno=%d). Проверьте IP и Wi-Fi.\n", ip, BJNP_PORT, errno);
        goto done;
    }

    set_timeouts2(sock, 60, 30);
    }
    bjnp_ctx_t bj;
    memset(&bj, 0, sizeof bj);
    int have_bj = 1;
    bj.sock = offline ? -1 : sock; bj.seq = 1; bj.session = session; bj.expect_resp = offline ? 0 : 1; bj.msg = &m;

    stp_set_outfunc(v, gp_outfunc);
    stp_set_outdata(v, &bj);

    image_ctx_t ic = { (const uint8_t *)rgba, cw, ch, black_only ? 1 : 0, width, cx0, cy0 };
    stp_image_t im;
    memset(&im, 0, sizeof im);
    im.init = img_init;
    im.reset = img_reset;
    im.width = img_width;
    im.height = img_height;
    im.get_row = img_get_row;
    im.get_appname = img_appname;
    im.conclude = img_conclude;
    im.rep = &ic;

    int vr = stp_verify(v);
    if (vr != 1) msg_add(&m, "stp_verify вернул %d\n", vr);

    stp_start_job(v, &im);
    int res = stp_print(v, &im);
    stp_end_job(v, &im);
    if (!offline) {
    usleep(800000);
    shutdown(sock, SHUT_WR);
    bjnp_send_udp_cmd(&addr, BJNP_CMD_CLOSE, session, &m);
    }

    if (res == 1 && !bj.failed) {
        ok = 1;
        if (!offline) msg_add(&m, "Отправлено принтеру: %zu байт\n", bj.total);
    } else {
        msg_add(&m, "Ошибка печати: stp_print=%d, отправлено %zu байт\n", res, bj.total);
    }
    msg_add(&m, "--- трассировка ---\nПакетов отправлено: %d, подтверждений получено: %d\n", bj.sent_packets, bj.resp_n);
    msg_add(&m, "Самое долгое ожидание подтверждения: %d мс (пакет №%d); без ответа с пакета: %d\n", bj.max_ms, bj.max_idx, bj.stalled_at);
    for (int i = 0; i < bj.resp_n && i < 3; i++) msg_hex(&m, "ответ", bj.resp[i], bj.resp_len[i]);
    if (bj.resp_n > 3) msg_hex(&m, "последний ответ", bj.last_resp, bj.last_resp_len);
    scan_stream(&m, bj.all, bj.all_len);
    msg_hex(&m, "начало потока Canon", bj.head, bj.head_len);
    msg_hex(&m, "конец потока Canon", bj.tail, bj.tail_len);
    (void)have_bj;
    if (offline && bj.all) {
        free(g_stream);
        g_stream = bj.all; g_stream_len = bj.all_len;
        bj.all = NULL; bj.all_len = 0;
        msg_add(&m, "Поток сформирован в памяти: %zu байт\n", g_stream_len);
    }
    free(bj.all);

done:
    if (sock >= 0) close(sock);
    if (v) stp_vars_destroy(v);
    if (rgba) (*env)->ReleaseByteArrayElements(env, j_rgba, rgba, JNI_ABORT);
    (*env)->ReleaseStringUTFChars(env, j_ip, ip);
    (*env)->ReleaseStringUTFChars(env, j_quality, quality_raw);
    (*env)->ReleaseStringUTFChars(env, j_media, media);
    (*env)->ReleaseStringUTFChars(env, j_xml_dir, xml_dir);
    values_free(&vals); values_free(&pm); values_free(&ink);

    char *out = (char *)calloc(MSG_CAP + 16, 1);
    snprintf(out, MSG_CAP + 16, "%s%s", ok ? "OK: " : "ERR: ", m.data);
    jstring ret = jstr(env, out);
    free(out);
    free(m.data);
    return ret;
}


JNIEXPORT jbyteArray JNICALL
Java_com_custom_mp495print_MainActivity_nativeTakeStream(JNIEnv *env, jobject thiz) {
    (void)thiz;
    if (!g_stream) return NULL;
    jbyteArray a = (*env)->NewByteArray(env, (jsize)g_stream_len);
    if (a) (*env)->SetByteArrayRegion(env, a, 0, (jsize)g_stream_len, (const jbyte *)g_stream);
    free(g_stream); g_stream = NULL; g_stream_len = 0;
    return a;
}
