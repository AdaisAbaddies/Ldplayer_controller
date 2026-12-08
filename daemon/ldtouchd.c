#include <arpa/inet.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/types.h>
#include <unistd.h>

#define DEFAULT_PORT 27182
#define MAX_SLOTS 16
#define PACKET_SIZE 8

#define OP_TOUCH_DOWN 0x01
#define OP_TOUCH_MOVE 0x02
#define OP_TOUCH_UP   0x03
#define OP_RESET_ALL  0x04
#define OP_KEY_DOWN   0x05
#define OP_KEY_UP     0x06
#define OP_PING       0x07
#define OP_PONG       0x08
#define OP_MOD_CMD    0x09

#define MOD_UDP_PORT  27190

typedef struct {
    int active;
    int hw_slot;
    int tracking_id;
    int x;
    int y;
} SlotState;

static volatile int g_running = 1;
static int g_input_fd = -1;
static int g_min_x = 0, g_max_x = 1279;
static int g_min_y = 0, g_max_y = 719;
static int g_max_slots = MAX_SLOTS;
static int g_active_count = 0;
static int g_next_tracking_id = 40000;
static SlotState g_slots[MAX_SLOTS];

static void handle_signal(int sig) {
    (void)sig;
    g_running = 0;
}

static inline int test_bit(const unsigned long *bits, int bit) {
    return (bits[bit / (sizeof(unsigned long) * 8)] >> (bit % (sizeof(unsigned long) * 8))) & 1;
}

static int open_touch_device(void) {
    DIR *dir = opendir("/dev/input");
    if (!dir) {
        perror("opendir /dev/input");
        return -1;
    }

    struct dirent *ent;
    int best_fd = -1;
    char best_path[128] = {0};

    while ((ent = readdir(dir)) != NULL) {
        if (strncmp(ent->d_name, "event", 5) != 0) continue;

        char path[128];
        snprintf(path, sizeof(path), "/dev/input/%s", ent->d_name);
        int fd = open(path, O_RDWR | O_NONBLOCK);
        if (fd < 0) {
            fd = open(path, O_WRONLY | O_NONBLOCK);
            if (fd < 0) continue;
        }

        unsigned long abs_bits[(ABS_MAX / (sizeof(unsigned long) * 8)) + 1] = {0};
        if (ioctl(fd, EVIOCGBIT(EV_ABS, sizeof(abs_bits)), abs_bits) >= 0) {
            if (test_bit(abs_bits, ABS_MT_POSITION_X) && test_bit(abs_bits, ABS_MT_POSITION_Y)) {
                struct input_absinfo abs_x = {0}, abs_y = {0}, abs_slot = {0};
                if (ioctl(fd, EVIOCGABS(ABS_MT_POSITION_X), &abs_x) == 0 &&
                    ioctl(fd, EVIOCGABS(ABS_MT_POSITION_Y), &abs_y) == 0 &&
                    abs_x.maximum > 0 && abs_y.maximum > 0) {
                    g_min_x = abs_x.minimum;
                    g_max_x = abs_x.maximum;
                    g_min_y = abs_y.minimum;
                    g_max_y = abs_y.maximum;
                    if (ioctl(fd, EVIOCGABS(ABS_MT_SLOT), &abs_slot) == 0 && abs_slot.maximum > 0) {
                        g_max_slots = abs_slot.maximum + 1;
                        if (g_max_slots > MAX_SLOTS) g_max_slots = MAX_SLOTS;
                    }
                    best_fd = fd;
                    strncpy(best_path, path, sizeof(best_path) - 1);
                    break;
                }
            }
        }
        close(fd);
    }

    closedir(dir);

    if (best_fd >= 0) {
        fprintf(stderr, "[ldtouchd] Opened %s (X:%d..%d Y:%d..%d slots:%d)\n",
                best_path, g_min_x, g_max_x, g_min_y, g_max_y, g_max_slots);
        fflush(stderr);
    }
    return best_fd;
}

static inline void push_ev(struct input_event *evs, int *count, uint16_t type, uint16_t code, int32_t value) {
    struct input_event *e = &evs[(*count)++];
    e->time.tv_sec = 0;
    e->time.tv_usec = 0;
    e->type = type;
    e->code = code;
    e->value = value;
}

static void flush_events(struct input_event *evs, int count) {
    if (g_input_fd < 0 || count <= 0) return;
    ssize_t bytes = (ssize_t)(count * sizeof(struct input_event));
    ssize_t written = write(g_input_fd, evs, bytes);
    (void)written;
}

static inline int norm_to_x(uint16_t nx) {
    int span = g_max_x - g_min_x;
    return g_min_x + (int)(((uint32_t)nx * (uint32_t)span + 32767u) / 65535u);
}

static inline int norm_to_y(uint16_t ny) {
    int span = g_max_y - g_min_y;
    return g_min_y + (int)(((uint32_t)ny * (uint32_t)span + 32767u) / 65535u);
}

static int query_kernel_state(int32_t tids[MAX_SLOTS], int *out_cur_slot) {
    for (int i = 0; i < MAX_SLOTS; i++) tids[i] = -1;
    if (out_cur_slot) *out_cur_slot = 0;
    if (g_input_fd < 0) return -1;

    struct {
        int32_t code;
        int32_t values[MAX_SLOTS];
    } req;
    memset(&req, 0, sizeof(req));
    req.code = ABS_MT_TRACKING_ID;
    int rc = ioctl(g_input_fd, EVIOCGMTSLOTS(sizeof(req)), &req);
    if (rc >= 0) {
        for (int i = 0; i < g_max_slots && i < MAX_SLOTS; i++) {
            tids[i] = req.values[i];
        }
    }

    if (out_cur_slot) {
        struct input_absinfo abs_slot;
        memset(&abs_slot, 0, sizeof(abs_slot));
        if (ioctl(g_input_fd, EVIOCGABS(ABS_MT_SLOT), &abs_slot) == 0) {
            int cur = abs_slot.value;
            if (cur >= 0 && cur < g_max_slots) *out_cur_slot = cur;
        }
    }
    return rc;
}

static int is_our_hw_slot(int hw_slot) {
    for (int i = 0; i < MAX_SLOTS; i++) {
        if (g_slots[i].active && g_slots[i].hw_slot == hw_slot) return 1;
    }
    return 0;
}

static int alloc_hw_slot(const int32_t kern_tids[MAX_SLOTS]) {
    // Prefer top slots (max-1 down to 8) so LDPlayer PC keys/mouse (slots 0..7) NEVER collide!
    int mid = g_max_slots / 2;
    if (mid < 1) mid = 1;
    for (int hw = g_max_slots - 1; hw >= mid; hw--) {
        if (!is_our_hw_slot(hw) && kern_tids[hw] < 0) return hw;
    }
    for (int hw = g_max_slots - 1; hw >= 0; hw--) {
        if (!is_our_hw_slot(hw) && kern_tids[hw] < 0) return hw;
    }
    for (int hw = g_max_slots - 1; hw >= 0; hw--) {
        if (!is_our_hw_slot(hw)) return hw;
    }
    return -1;
}

static int count_external_active_slots(const int32_t kern_tids[MAX_SLOTS]) {
    int ext = 0;
    for (int hw = 0; hw < g_max_slots && hw < MAX_SLOTS; hw++) {
        if (kern_tids[hw] >= 0 && !is_our_hw_slot(hw)) {
            ext++;
        }
    }
    return ext;
}

static void emit_touch_down(int vslot, int x, int y) {
    if (vslot < 0 || vslot >= MAX_SLOTS) return;
    struct input_event evs[16];
    int n = 0;

    int32_t kern_tids[MAX_SLOTS];
    int prev_hw_slot = 0;
    query_kernel_state(kern_tids, &prev_hw_slot);

    if (g_slots[vslot].active) {
        int hw = g_slots[vslot].hw_slot;
        if (hw < 0 || hw >= g_max_slots) return;
        if (g_slots[vslot].x == x && g_slots[vslot].y == y) return;
        push_ev(evs, &n, EV_ABS, ABS_MT_SLOT, hw);
        push_ev(evs, &n, EV_ABS, ABS_MT_POSITION_X, x);
        push_ev(evs, &n, EV_ABS, ABS_MT_POSITION_Y, y);
        g_slots[vslot].x = x;
        g_slots[vslot].y = y;
        int ext_active = count_external_active_slots(kern_tids);
        if (ext_active > 0 && prev_hw_slot != hw) {
            push_ev(evs, &n, EV_ABS, ABS_MT_SLOT, prev_hw_slot);
        }
        push_ev(evs, &n, EV_SYN, SYN_REPORT, 0);
        flush_events(evs, n);
        return;
    }

    int hw = alloc_hw_slot(kern_tids);
    if (hw < 0) return;

    int ext_active = count_external_active_slots(kern_tids);
    int total_before = g_active_count + ext_active;

    int tid = g_next_tracking_id++;
    if (g_next_tracking_id > 60000) g_next_tracking_id = 40000;

    g_slots[vslot].active = 1;
    g_slots[vslot].hw_slot = hw;
    g_slots[vslot].tracking_id = tid;
    g_slots[vslot].x = x;
    g_slots[vslot].y = y;
    g_active_count++;

    push_ev(evs, &n, EV_ABS, ABS_MT_SLOT, hw);
    push_ev(evs, &n, EV_ABS, ABS_MT_TRACKING_ID, tid);
    push_ev(evs, &n, EV_ABS, ABS_MT_POSITION_X, x);
    push_ev(evs, &n, EV_ABS, ABS_MT_POSITION_Y, y);
    push_ev(evs, &n, EV_ABS, ABS_MT_PRESSURE, 1);

    if (total_before == 0) {
        push_ev(evs, &n, EV_KEY, BTN_TOUCH, 1);
    }

    // Restore kernel ABS_MT_SLOT cursor only if PC currently holds a slot
    if (ext_active > 0 && prev_hw_slot != hw) {
        push_ev(evs, &n, EV_ABS, ABS_MT_SLOT, prev_hw_slot);
    }
    push_ev(evs, &n, EV_SYN, SYN_REPORT, 0);
    flush_events(evs, n);
}

static void emit_touch_move(int vslot, int x, int y) {
    if (vslot < 0 || vslot >= MAX_SLOTS) return;
    if (!g_slots[vslot].active) {
        emit_touch_down(vslot, x, y);
        return;
    }
    if (g_slots[vslot].x == x && g_slots[vslot].y == y) return;

    int hw = g_slots[vslot].hw_slot;
    if (hw < 0 || hw >= g_max_slots) return;

    int32_t kern_tids[MAX_SLOTS];
    int prev_hw_slot = 0;
    query_kernel_state(kern_tids, &prev_hw_slot);

    struct input_event evs[8];
    int n = 0;

    push_ev(evs, &n, EV_ABS, ABS_MT_SLOT, hw);
    // Self-heal if kernel somehow lost our tracking ID
    if (kern_tids[hw] != g_slots[vslot].tracking_id) {
        push_ev(evs, &n, EV_ABS, ABS_MT_TRACKING_ID, g_slots[vslot].tracking_id);
        push_ev(evs, &n, EV_ABS, ABS_MT_PRESSURE, 1);
        push_ev(evs, &n, EV_KEY, BTN_TOUCH, 1);
    }
    push_ev(evs, &n, EV_ABS, ABS_MT_POSITION_X, x);
    push_ev(evs, &n, EV_ABS, ABS_MT_POSITION_Y, y);
    g_slots[vslot].x = x;
    g_slots[vslot].y = y;
    int ext_active = count_external_active_slots(kern_tids);
    if (ext_active > 0 && prev_hw_slot != hw) {
        push_ev(evs, &n, EV_ABS, ABS_MT_SLOT, prev_hw_slot);
    }
    push_ev(evs, &n, EV_SYN, SYN_REPORT, 0);
    flush_events(evs, n);
}

static void emit_touch_up(int vslot) {
    if (vslot < 0 || vslot >= MAX_SLOTS) return;
    if (!g_slots[vslot].active) return;

    int hw = g_slots[vslot].hw_slot;
    int32_t kern_tids[MAX_SLOTS];
    int prev_hw_slot = 0;
    query_kernel_state(kern_tids, &prev_hw_slot);

    g_slots[vslot].active = 0;
    g_slots[vslot].hw_slot = -1;
    g_slots[vslot].tracking_id = -1;
    if (g_active_count > 0) g_active_count--;

    int ext_active = count_external_active_slots(kern_tids);

    struct input_event evs[8];
    int n = 0;
    if (hw >= 0 && hw < g_max_slots) {
        push_ev(evs, &n, EV_ABS, ABS_MT_SLOT, hw);
        push_ev(evs, &n, EV_ABS, ABS_MT_PRESSURE, 0);
        push_ev(evs, &n, EV_ABS, ABS_MT_TRACKING_ID, -1);
        if (g_active_count == 0 && ext_active == 0) {
            push_ev(evs, &n, EV_KEY, BTN_TOUCH, 0);
        }
        if (ext_active > 0 && prev_hw_slot != hw && prev_hw_slot >= 0 && prev_hw_slot < g_max_slots) {
            push_ev(evs, &n, EV_ABS, ABS_MT_SLOT, prev_hw_slot);
        }
        push_ev(evs, &n, EV_SYN, SYN_REPORT, 0);
        flush_events(evs, n);
    }
}

static int g_mod_udp_fd = -1;

static void send_mod_udp(uint8_t feature, uint8_t value) {
    if (g_mod_udp_fd < 0) {
        g_mod_udp_fd = socket(AF_INET, SOCK_DGRAM, 0);
    }
    if (g_mod_udp_fd < 0) return;
    struct sockaddr_in dst;
    memset(&dst, 0, sizeof(dst));
    dst.sin_family = AF_INET;
    dst.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    dst.sin_port = htons(MOD_UDP_PORT);
    uint8_t msg[4] = {'F', 'L', feature, value};
    ssize_t sr = sendto(g_mod_udp_fd, msg, sizeof(msg), MSG_DONTWAIT, (struct sockaddr *)&dst, sizeof(dst));
    if (sr < 0) {
        fprintf(stderr, "[ldtouchd] mod_udp failed rc=%zd errno=%d\n", sr, errno);
        fflush(stderr);
    }
}

static void emit_reset_all(void) {
    int32_t kern_tids[MAX_SLOTS];
    int prev_hw_slot = 0;
    query_kernel_state(kern_tids, &prev_hw_slot);

    struct input_event evs[MAX_SLOTS * 4 + 6];
    int n = 0;
    int released = 0;

    for (int i = 0; i < MAX_SLOTS; i++) {
        if (g_slots[i].active) {
            int hw = g_slots[i].hw_slot;
            g_slots[i].active = 0;
            g_slots[i].hw_slot = -1;
            g_slots[i].tracking_id = -1;
            if (hw >= 0 && hw < g_max_slots) {
                push_ev(evs, &n, EV_ABS, ABS_MT_SLOT, hw);
                push_ev(evs, &n, EV_ABS, ABS_MT_PRESSURE, 0);
                push_ev(evs, &n, EV_ABS, ABS_MT_TRACKING_ID, -1);
                released++;
            }
        }
    }
    g_active_count = 0;
    int ext_active = count_external_active_slots(kern_tids);
    if (released > 0) {
        if (ext_active == 0) {
            push_ev(evs, &n, EV_KEY, BTN_TOUCH, 0);
        }
        if (ext_active > 0 && prev_hw_slot >= 0 && prev_hw_slot < g_max_slots) {
            push_ev(evs, &n, EV_ABS, ABS_MT_SLOT, prev_hw_slot);
        }
        push_ev(evs, &n, EV_SYN, SYN_REPORT, 0);
        flush_events(evs, n);
    }
    send_mod_udp(1, 0);
}

static void emit_key(uint16_t keycode, int down) {
    struct input_event evs[4];
    int n = 0;
    push_ev(evs, &n, EV_KEY, keycode, down ? 1 : 0);
    push_ev(evs, &n, EV_SYN, SYN_REPORT, 0);
    flush_events(evs, n);
}

static void handle_packet(int client_fd, const uint8_t pkt[PACKET_SIZE]) {
    uint8_t op = pkt[0];
    uint8_t slot = pkt[1];
    uint16_t p1 = (uint16_t)(pkt[2] | ((uint16_t)pkt[3] << 8));
    uint16_t p2 = (uint16_t)(pkt[4] | ((uint16_t)pkt[5] << 8));

    switch (op) {
        case OP_TOUCH_DOWN:
            emit_touch_down(slot, norm_to_x(p1), norm_to_y(p2));
            break;
        case OP_TOUCH_MOVE:
            emit_touch_move(slot, norm_to_x(p1), norm_to_y(p2));
            break;
        case OP_TOUCH_UP:
            emit_touch_up(slot);
            break;
        case OP_RESET_ALL:
            emit_reset_all();
            break;
        case OP_KEY_DOWN:
            emit_key(p1, 1);
            break;
        case OP_KEY_UP:
            emit_key(p1, 0);
            break;
        case OP_MOD_CMD:
            send_mod_udp(slot, (uint8_t)(p1 & 0xFF));
            break;
        case OP_PING: {
            uint8_t pong[PACKET_SIZE];
            memcpy(pong, pkt, PACKET_SIZE);
            pong[0] = OP_PONG;
            ssize_t w = send(client_fd, pong, PACKET_SIZE, MSG_NOSIGNAL);
            (void)w;
            break;
        }
        default:
            break;
    }
}

int main(int argc, char **argv) {
    int port = DEFAULT_PORT;
    if (argc > 1) {
        int parsed = atoi(argv[1]);
        if (parsed > 0 && parsed < 65536) port = parsed;
    }

    signal(SIGINT, handle_signal);
    signal(SIGTERM, handle_signal);
    signal(SIGPIPE, SIG_IGN);

    memset(g_slots, 0, sizeof(g_slots));
    for (int i = 0; i < MAX_SLOTS; i++) {
        g_slots[i].hw_slot = -1;
        g_slots[i].tracking_id = -1;
    }

    g_input_fd = open_touch_device();
    if (g_input_fd < 0) {
        fprintf(stderr, "[ldtouchd] ERROR: Could not open multi-touch /dev/input/eventX device\n");
        return 1;
    }

    int srv = socket(AF_INET, SOCK_STREAM, 0);
    if (srv < 0) {
        perror("socket");
        return 1;
    }

    int opt = 1;
    setsockopt(srv, SOL_SOCKET, SO_REUSEADDR, &opt, sizeof(opt));

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = htons((uint16_t)port);

    if (bind(srv, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        perror("bind");
        close(srv);
        return 1;
    }

    if (listen(srv, 4) < 0) {
        perror("listen");
        close(srv);
        return 1;
    }

    fprintf(stderr, "[ldtouchd] Listening on 127.0.0.1:%d (ready)\n", port);
    fflush(stderr);

    uint8_t buf[4096];
    while (g_running) {
        int cli = accept(srv, NULL, NULL);
        if (cli < 0) {
            if (errno == EINTR) continue;
            break;
        }

        int nodelay = 1;
        setsockopt(cli, IPPROTO_TCP, TCP_NODELAY, &nodelay, sizeof(nodelay));
        int quickack = 1;
        setsockopt(cli, IPPROTO_TCP, TCP_QUICKACK, &quickack, sizeof(quickack));

        fprintf(stderr, "[ldtouchd] Bridge connected\n");
        fflush(stderr);

        size_t buffered = 0;
        while (g_running) {
            ssize_t r = recv(cli, buf + buffered, sizeof(buf) - buffered, 0);
            if (r <= 0) break;
            buffered += (size_t)r;

            size_t offset = 0;
            while (buffered - offset >= PACKET_SIZE) {
                handle_packet(cli, buf + offset);
                offset += PACKET_SIZE;
            }
            if (offset > 0 && offset < buffered) {
                memmove(buf, buf + offset, buffered - offset);
            }
            buffered -= offset;
        }

        emit_reset_all();
        close(cli);
        fprintf(stderr, "[ldtouchd] Bridge disconnected (all touches released)\n");
        fflush(stderr);
    }

    emit_reset_all();
    close(srv);
    close(g_input_fd);
    return 0;
}
