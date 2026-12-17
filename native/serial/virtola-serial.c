/*
 * Virtola serial: one serial port of a machine, run by the app on Android.
 *
 * Opens a pseudo-terminal; the app binds its slave into the machine as
 * /dev/ttyACM<n> or /dev/ttyUSB<n>, so programs there use it like a USB
 * serial adapter. The app talks to the real adapter (see SerialBridge.kt)
 * and to this program through pipes:
 *
 *   stdin   bytes from the adapter, written to programs in the machine
 *   stdout  bytes from programs in the machine, for the adapter
 *   stderr  one line per event:
 *             PTY <path>                       at start: the slave to bind
 *             OPEN / CLOSE                     a program opened / closed it
 *             LINE <baud> <bits> <N|E|O> <1|2> line settings while open
 *
 * A pseudo-terminal shares the settings of its slave with the master, so a
 * program's baud rate and stop bits are read here and passed on. Linux keeps
 * pseudo-terminals at 8 data bits without parity, so other framings cannot
 * be passed on (setting them fails, as for adapters that lack them). It has
 * no modem lines; the app raises DTR and RTS while the port is open, as Linux
 * does for real adapters (this resets Arduino boards for uploads).
 *
 * Ends when stdin closes.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pty.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <termios.h>
#include <unistd.h>

/* How often line settings and the open state are checked. */
#define CHECK_MS 100

static const struct {
    speed_t code;
    unsigned baud;
} SPEEDS[] = {
    {B50, 50},         {B75, 75},           {B110, 110},         {B134, 134},
    {B150, 150},       {B200, 200},         {B300, 300},         {B600, 600},
    {B1200, 1200},     {B1800, 1800},       {B2400, 2400},       {B4800, 4800},
    {B9600, 9600},     {B19200, 19200},     {B38400, 38400},     {B57600, 57600},
    {B115200, 115200}, {B230400, 230400},   {B460800, 460800},   {B500000, 500000},
    {B576000, 576000}, {B921600, 921600},   {B1000000, 1000000}, {B1152000, 1152000},
    {B1500000, 1500000}, {B2000000, 2000000}, {B2500000, 2500000}, {B3000000, 3000000},
    {B3500000, 3500000}, {B4000000, 4000000},
};

static unsigned baud_of(speed_t code) {
    for (size_t i = 0; i < sizeof(SPEEDS) / sizeof(SPEEDS[0]); i++)
        if (SPEEDS[i].code == code) return SPEEDS[i].baud;
    return 9600;
}

/* The line settings as an event line, e.g. "LINE 115200 8 N 1". */
static void describe(int master, char *out, size_t len) {
    struct termios t;
    if (tcgetattr(master, &t) != 0) {
        snprintf(out, len, "LINE 9600 8 N 1");
        return;
    }
    unsigned bits = (t.c_cflag & CSIZE) == CS5 ? 5 : (t.c_cflag & CSIZE) == CS6 ? 6
                    : (t.c_cflag & CSIZE) == CS7 ? 7 : 8;
    char parity = !(t.c_cflag & PARENB) ? 'N' : (t.c_cflag & PARODD) ? 'O' : 'E';
    snprintf(out, len, "LINE %u %u %c %d", baud_of(cfgetospeed(&t)), bits, parity,
             (t.c_cflag & CSTOPB) ? 2 : 1);
}

static int write_all(int fd, const char *p, size_t n) {
    while (n > 0) {
        ssize_t w = write(fd, p, n);
        if (w < 0 && (errno == EINTR || errno == EAGAIN)) {
            if (errno == EAGAIN) poll(&(struct pollfd){.fd = fd, .events = POLLOUT}, 1, CHECK_MS);
            continue;
        }
        if (w <= 0) return -1;
        p += w;
        n -= (size_t)w;
    }
    return 0;
}

static void event(const char *line) {
    dprintf(2, "%s\n", line);
}


int main(void) {
    signal(SIGPIPE, SIG_IGN);
    int master, slave;
    char name[64];
    if (openpty(&master, &slave, name, NULL, NULL) != 0) {
        dprintf(2, "ERROR openpty: %s\n", strerror(errno));
        return 1;
    }
    /* Raw by default, like a freshly plugged adapter at 9600 baud. */
    struct termios t;
    tcgetattr(slave, &t);
    cfmakeraw(&t);
    cfsetispeed(&t, B9600);
    cfsetospeed(&t, B9600);
    t.c_cflag |= CLOCAL | CREAD;
    tcsetattr(slave, TCSANOW, &t);
    /* Only programs in the machine hold the slave, so its use can be seen. */
    close(slave);
    fcntl(master, F_SETFL, fcntl(master, F_GETFL) | O_NONBLOCK);
    char line[64];
    snprintf(line, sizeof(line), "PTY %s", name);
    event(line);

    int open_now = 0;
    char settings[64] = "";
    char buf[16384];
    for (;;) {
        /* Data the machine wrote, even by a program that has closed the
         * port again; the master reports a hang-up while nobody has it. */
        struct pollfd m = {.fd = master, .events = POLLIN};
        poll(&m, 1, 0);
        if (m.revents & POLLIN) {
            ssize_t n = read(master, buf, sizeof(buf));
            if (n > 0 && write_all(1, buf, (size_t)n) != 0) return 0;
        }
        int was_open = open_now;
        open_now = !(m.revents & POLLHUP);
        if (open_now != was_open) event(open_now ? "OPEN" : "CLOSE");
        if (open_now) {
            char now[64];
            describe(master, now, sizeof(now));
            if (strcmp(now, settings) != 0) {
                strcpy(settings, now);
                event(settings);
            }
        } else {
            settings[0] = 0;
        }
        if (m.revents & POLLIN) continue;

        /* Wait for either side; while closed, only stdin can wake us. */
        struct pollfd p[2] = {{.fd = 0, .events = POLLIN}, {.fd = master, .events = POLLIN}};
        if (poll(p, open_now ? 2 : 1, CHECK_MS) < 0 && errno != EINTR) return 1;
        if (p[0].revents & (POLLIN | POLLHUP)) {
            ssize_t n = read(0, buf, sizeof(buf));
            if (n <= 0) return 0;
            /* Nobody listening: dropped, as a closed port drops input. */
            if (open_now) write_all(master, buf, (size_t)n);
        }
    }
}
