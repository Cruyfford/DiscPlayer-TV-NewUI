#ifndef DVDGLUE_H
#define DVDGLUE_H

#include <stdint.h>

#define DVDGLUE_DEVICE "usbdvd"

#define GLUE_DIR_NONE 0
#define GLUE_DIR_IN   1
#define GLUE_DIR_OUT  2

/* Send one SCSI/MMC command. Returns 0 on success, -1 on failure. */
typedef int (*dvdglue_scsi_fn)(const uint8_t *cdb, int cdb_len,
                               uint8_t *buf, int len, int dir);
/* Read raw 2048-byte sectors. Returns sectors read, or -1. */
typedef int (*dvdglue_read_fn)(long long lba, int count, uint8_t *buf);

void dvdglue_set_callbacks(dvdglue_scsi_fn scsi, dvdglue_read_fn rd);

#endif
