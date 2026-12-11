/*
 * Force-included before every libdvdcss source file.
 *
 * libdvdcss is built for its normal Linux code path (block device + Linux
 * DVD ioctls). Here the system headers are pulled in first, then the libc
 * calls libdvdcss makes on the drive are redirected to dvdglue_* functions,
 * which talk to the USB optical drive through Android's USB host API.
 */
#ifndef DVDGLUE_PRE_H
#define DVDGLUE_PRE_H

#include <stdio.h>
#include <stdlib.h>
#include <stdint.h>
#include <string.h>
#include <errno.h>
#include <unistd.h>
#include <fcntl.h>
#include <sys/types.h>
#include <sys/stat.h>
#include <sys/ioctl.h>
#include <sys/uio.h>
#include <linux/cdrom.h>

int       dvdglue_open(const char *path, int flags, ...);
int       dvdglue_close(int fd);
long long dvdglue_lseek(int fd, long long off, int whence);
ssize_t   dvdglue_read(int fd, void *buf, size_t n);
ssize_t   dvdglue_readv(int fd, const struct iovec *iov, int cnt);
int       dvdglue_ioctl(int fd, unsigned long req, ...);
int       dvdglue_fstat(int fd, struct stat *st);

#define open   dvdglue_open
#define close  dvdglue_close
#define lseek  dvdglue_lseek
#define lseek64 dvdglue_lseek
#define open64 dvdglue_open
#define off64_t long long
#define read   dvdglue_read
#define readv  dvdglue_readv
#define ioctl  dvdglue_ioctl
#define fstat  dvdglue_fstat
/* DVDs are larger than 2 GB: keep byte offsets 64-bit on 32-bit ARM too. */
#define off_t  long long

#endif
