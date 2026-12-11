/*
 * Emulates the small part of the Linux CD-ROM driver that libdvdcss uses
 * (open/seek/read on the device node plus the DVD_READ_STRUCT, DVD_AUTH and
 * CDROM_SEND_PACKET ioctls) on top of raw MMC commands sent over USB.
 * The ioctl -> MMC translation follows drivers/cdrom/cdrom.c in Linux.
 */
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <unistd.h>
#include <fcntl.h>
#include <sys/types.h>
#include <sys/stat.h>
#include <sys/uio.h>
#include <sys/ioctl.h>
#include <linux/cdrom.h>

#include "dvdglue.h"

#ifdef __ANDROID__
#include <android/log.h>
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, "dvdglue", __VA_ARGS__)
#else
#define LOGD(...) do { fprintf(stderr, __VA_ARGS__); fputc('\n', stderr); } while (0)
#endif

#define FAKE_FD    0x7D7D
#define SECTOR     2048

#define MMC_REPORT_KEY      0xA4
#define MMC_SEND_KEY        0xA3
#define MMC_READ_DVD_STRUCT 0xAD

static dvdglue_scsi_fn g_scsi;
static dvdglue_read_fn g_read;
static long long g_pos;

void dvdglue_set_callbacks(dvdglue_scsi_fn scsi, dvdglue_read_fn rd)
{
    g_scsi = scsi;
    g_read = rd;
}

static int do_scsi(uint8_t *cdb, uint8_t *buf, int len, int dir)
{
    if (!g_scsi) return -1;
    return g_scsi(cdb, 12, buf, len, dir);
}

/* ---------------------------------------------------------------- libc */

int dvdglue_open(const char *path, int flags, ...)
{
    if (path && strcmp(path, DVDGLUE_DEVICE) == 0) {
        g_pos = 0;
        return FAKE_FD;
    }
    int mode = 0;
    if (flags & O_CREAT) {
        va_list ap;
        va_start(ap, flags);
        mode = va_arg(ap, int);
        va_end(ap);
    }
    return open(path, flags, mode);
}

int dvdglue_close(int fd)
{
    if (fd == FAKE_FD) return 0;
    return close(fd);
}

long long dvdglue_lseek(int fd, long long off, int whence)
{
    if (fd != FAKE_FD) return lseek(fd, (off_t)off, whence);
    switch (whence) {
    case SEEK_SET: g_pos = off; break;
    case SEEK_CUR: g_pos += off; break;
    default: errno = EINVAL; return -1;
    }
    if (g_pos < 0) { g_pos = 0; errno = EINVAL; return -1; }
    return g_pos;
}

ssize_t dvdglue_read(int fd, void *buf, size_t n)
{
    if (fd != FAKE_FD) return read(fd, buf, n);
    if (!g_read) { errno = EIO; return -1; }
    int count = (int)(n / SECTOR);
    if (count <= 0) return 0;
    int got = g_read(g_pos / SECTOR, count, (uint8_t *)buf);
    if (got < 0) { errno = EIO; return -1; }
    g_pos += (long long)got * SECTOR;
    return (ssize_t)got * SECTOR;
}

ssize_t dvdglue_readv(int fd, const struct iovec *iov, int cnt)
{
    if (fd != FAKE_FD) return readv(fd, iov, cnt);
    ssize_t total = 0;
    for (int i = 0; i < cnt; i++) {
        ssize_t r = dvdglue_read(fd, iov[i].iov_base, iov[i].iov_len);
        if (r < 0) return total ? total : -1;
        total += r;
        if ((size_t)r < iov[i].iov_len) break;
    }
    return total;
}

int dvdglue_fstat(int fd, struct stat *st)
{
    if (fd != FAKE_FD) return fstat(fd, st);
    /* Unknown file type: libdvdcss then assumes a drive and uses ioctls. */
    errno = ENOSYS;
    return -1;
}

/* ------------------------------------------------------- DVD_READ_STRUCT */

static int read_struct(dvd_struct *s)
{
    uint8_t cdb[12] = {0};
    uint8_t buf[4 + 2048];
    int len;

    cdb[0] = MMC_READ_DVD_STRUCT;
    switch (s->type) {
    case DVD_STRUCT_COPYRIGHT:
        len = 8;
        cdb[6] = s->copyright.layer_num;
        cdb[7] = DVD_STRUCT_COPYRIGHT;
        break;
    case DVD_STRUCT_DISCKEY:
        len = 4 + 2048;
        cdb[7] = DVD_STRUCT_DISCKEY;
        cdb[10] = (uint8_t)(s->disckey.agid << 6);
        break;
    default:
        LOGD("read_struct: unsupported type %d", s->type);
        errno = EINVAL;
        return -1;
    }
    cdb[8] = (uint8_t)(len >> 8);
    cdb[9] = (uint8_t)len;
    memset(buf, 0, sizeof(buf));
    if (do_scsi(cdb, buf, len, GLUE_DIR_IN) != 0) { errno = EIO; return -1; }

    if (s->type == DVD_STRUCT_COPYRIGHT) {
        s->copyright.cpst = buf[4];
        s->copyright.rmi  = buf[5];
    } else {
        memcpy(s->disckey.value, buf + 4, 2048);
    }
    return 0;
}

/* -------------------------------------------------------------- DVD_AUTH */

static int report_key(uint8_t *buf, int agid, int format, int lba, int len)
{
    uint8_t cdb[12] = {0};
    cdb[0] = MMC_REPORT_KEY;
    if (format == 4) {
        cdb[2] = (uint8_t)(lba >> 24);
        cdb[3] = (uint8_t)(lba >> 16);
        cdb[4] = (uint8_t)(lba >> 8);
        cdb[5] = (uint8_t)lba;
    }
    cdb[8] = (uint8_t)(len >> 8);
    cdb[9] = (uint8_t)len;
    cdb[10] = (uint8_t)(format | (agid << 6));
    return do_scsi(cdb, buf, len, len ? GLUE_DIR_IN : GLUE_DIR_NONE);
}

static int send_key(uint8_t *buf, int agid, int format, int len)
{
    uint8_t cdb[12] = {0};
    cdb[0] = MMC_SEND_KEY;
    cdb[8] = (uint8_t)(len >> 8);
    cdb[9] = (uint8_t)len;
    cdb[10] = (uint8_t)(format | (agid << 6));
    return do_scsi(cdb, buf, len, GLUE_DIR_OUT);
}

static int auth(dvd_authinfo *ai)
{
    uint8_t buf[20];
    int i;
    memset(buf, 0, sizeof(buf));

    switch (ai->type) {
    case DVD_LU_SEND_AGID:
        if (report_key(buf, ai->lsa.agid, 0, 0, 8)) goto fail;
        ai->lsa.agid = buf[7] >> 6;
        return 0;

    case DVD_LU_SEND_KEY1:
        if (report_key(buf, ai->lsk.agid, 2, 0, 12)) goto fail;
        for (i = 0; i < 5; i++) ai->lsk.key[i] = buf[4 + i];
        return 0;

    case DVD_LU_SEND_CHALLENGE:
        if (report_key(buf, ai->lsc.agid, 1, 0, 16)) goto fail;
        for (i = 0; i < 10; i++) ai->lsc.chal[i] = buf[4 + i];
        return 0;

    case DVD_LU_SEND_TITLE_KEY:
        if (report_key(buf, ai->lstk.agid, 4, ai->lstk.lba, 12)) goto fail;
        ai->lstk.cpm    = (buf[4] >> 7) & 1;
        ai->lstk.cp_sec = (buf[4] >> 6) & 1;
        ai->lstk.cgms   = (buf[4] >> 4) & 3;
        for (i = 0; i < 5; i++) ai->lstk.title_key[i] = buf[5 + i];
        return 0;

    case DVD_LU_SEND_ASF:
        if (report_key(buf, ai->lsasf.agid, 5, 0, 8)) goto fail;
        ai->lsasf.asf = buf[7] & 1;
        return 0;

    case DVD_HOST_SEND_CHALLENGE:
        buf[1] = 0xe;
        for (i = 0; i < 10; i++) buf[4 + i] = ai->hsc.chal[i];
        if (send_key(buf, ai->hsc.agid, 1, 16)) goto fail;
        ai->type = DVD_LU_SEND_KEY1;
        return 0;

    case DVD_HOST_SEND_KEY2:
        buf[1] = 0xa;
        for (i = 0; i < 5; i++) buf[4 + i] = ai->hsk.key[i];
        if (send_key(buf, ai->hsk.agid, 3, 12)) {
            ai->type = DVD_AUTH_FAILURE;
            goto fail;
        }
        ai->type = DVD_AUTH_ESTABLISHED;
        return 0;

    case DVD_INVALIDATE_AGID:
        if (report_key(buf, ai->lsa.agid, 0x3f, 0, 0)) goto fail;
        return 0;

    case DVD_LU_SEND_RPC_STATE:
        if (report_key(buf, 0, 8, 0, 8)) goto fail;
        ai->lrpcs.type        = (buf[4] >> 6) & 3;
        ai->lrpcs.vra         = (buf[4] >> 3) & 7;
        ai->lrpcs.ucca        = buf[4] & 7;
        ai->lrpcs.region_mask = buf[5];
        ai->lrpcs.rpc_scheme  = buf[6];
        return 0;

    default:
        LOGD("auth: unsupported type %d", ai->type);
        errno = EINVAL;
        return -1;
    }
fail:
    errno = EIO;
    return -1;
}

/* ----------------------------------------------------- CDROM_SEND_PACKET */

static int send_packet(struct cdrom_generic_command *cgc)
{
    int dir;
    switch (cgc->data_direction) {
    case CGC_DATA_READ:  dir = GLUE_DIR_IN; break;
    case CGC_DATA_WRITE: dir = GLUE_DIR_OUT; break;
    default:             dir = GLUE_DIR_NONE; break;
    }
    int len = cgc->buffer ? (int)cgc->buflen : 0;
    if (len == 0) dir = GLUE_DIR_NONE;
    if (do_scsi(cgc->cmd, cgc->buffer, len, dir) != 0) {
        cgc->stat = -1;
        errno = EIO;
        return -1;
    }
    cgc->stat = 0;
    return 0;
}

int dvdglue_ioctl(int fd, unsigned long req, ...)
{
    va_list ap;
    va_start(ap, req);
    void *arg = va_arg(ap, void *);
    va_end(ap);

    if (fd != FAKE_FD) return ioctl(fd, req, arg);

    switch (req) {
    case DVD_READ_STRUCT:   return read_struct((dvd_struct *)arg);
    case DVD_AUTH:          return auth((dvd_authinfo *)arg);
    case CDROM_SEND_PACKET: return send_packet((struct cdrom_generic_command *)arg);
    default:
        LOGD("ioctl: unsupported request 0x%lx", req);
        errno = ENOTTY;
        return -1;
    }
}
