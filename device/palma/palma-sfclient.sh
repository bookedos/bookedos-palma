#!/system/bin/sh
# Palma: SurfaceFlinger must composite every layer into one full-screen buffer (client composition) from its first
# multi-layer frame. The Palma's kernel e-paper hook (onyx_tcon_display_extbuf_backup_from_fb) copies a full
# 1648x832x4 frame from EVERY plane's buffer; a small layer on its own hardware plane makes it read past that buffer
# and the kernel panics (the third ginkgo DSU guest, 2026-11-19, 86 s after boot). Stock's Onyx SurfaceFlinger always
# composites on the GPU. SurfaceFlinger's transaction 1008 (mDebugDisableHWC) does the same for a generic one.
# init starts this as soon as surfaceflinger is running (and again on every restart of it); it retries until
# SurfaceFlinger answers, for up to 60 s.
i=0
while [ $i -lt 600 ]; do
    r=$(/system/bin/service call SurfaceFlinger 1008 i32 1 2>&1)
    case "$r" in
        *"Parcel(NULL)"*) echo "palma-sfclient: SurfaceFlinger client composition on (after $i tries)" > /dev/kmsg; exit 0;;
    esac
    i=$((i + 1))
    sleep 0.1
done
echo "palma-sfclient: SurfaceFlinger did not answer 1008: $r" > /dev/kmsg
exit 1
