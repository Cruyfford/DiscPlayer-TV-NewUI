# DiscPlayer-TV NewUI

DiscPlayer-TV Premium with a new cinematic dark interface: amber accent, IBM Plex Sans Arabic, amber focus ring for the remote. Separate Android TV APK (`com.cruyfford.discplayer.newui`), installs next to Premium. The Premium repository is unchanged.

Download: [DiscPlayer-TV-NewUI.apk](../../releases/download/latest/DiscPlayer-TV-NewUI.apk)

- Inherited DVD-Video engine (USB SCSI + libdvdcss, VLC playback).
- Experimental ISO 9660/Joliet media-file discs: MP4, MKV, AVI, MPEG, MP3, FLAC and more; compatible CD/DVD/BD hardware required.
- Experimental audio CD TOC and PCM streaming; hardware testing and audio byte-order verification required.

## Premium pack

| Feature | How it works |
|---|---|
| Real DVD menus | Settings → «قائمة القرص الأصلية» or the «قائمة القرص» button. The disc is exposed as a decrypted image through `StorageManager.openProxyFileDescriptor` (Android 8+) and played by VLC's dvdnav; the remote moves between menu buttons. |
| Chapters | Read from the IFO program map (time + exact byte offset). «الفصول» tab; Channel ▲▼ / Page / Skip keys jump between chapters. |
| Online subtitles | OpenSubtitles inside the app (Arabic/English). Works without a key through the public REST API; an optional OpenSubtitles.com API key (Settings) adds the new API. Files are converted to UTF-8 (Windows-1256 aware) and remembered per title. |
| Subtitle style | Size, colour, dark background box, bold — for text subtitles (DVD bitmap subtitles cannot be restyled). |
| «شوهد مؤخراً» library | Every disc played is listed on the home screen with poster, date and progress. |
| Night mode | VLC compressor: quieter explosions, clearer dialogue. |
| Speed and sleep timer | 0.75×–2×; stop after 15–120 min or at the end of the title. |
| Next episode / skip intro | 10-second countdown card before the end of an episode; «تخطي المقدمة» jumps to chapter 2, a saved time, or a guess it learns from your correction. |
| Copy the disc | Whole DVD as a decrypted ISO (menus kept), titles as MPG (all tracks kept), Audio CD as WAV, data-disc files as is — to a USB stick/hard disk, internal storage or a picked folder. FAT32 sticks cannot hold files over 4 GB. |
| Audio CD names | MusicBrainz disc ID → album, artist, track names; cover from the Cover Art Archive. |
| Screensaver | After 3 minutes idle (home) or paused (player): slowly drifting artwork with the clock. |

Not implemented: UDF-only discs, Blu-ray menus and playlists, protected Blu-ray/UHD, raw Mode 2 VCD/SVCD, ISO image playback. No physical drive testing performed.
