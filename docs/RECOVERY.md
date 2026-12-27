# Going back to Boox's software

The backup you took before installing holds every byte of the Palma as it was: Boox's system, the factory calibration and
your data at that moment.

1. With BookedOS running, turn on USB debugging, connect the cable, allow the computer, and run `adb reboot edl`.
2. Start the installer, choose **Restore a backup** and pick your backup.
3. It checks every file of the backup, compares the Palma with it, writes only what differs, then compares everything once
   more. On the Palma this was done on, writing took about 40 minutes.

Parts that belong to your one Palma, such as its calibration, are asked about one by one when they differ.

Keep the backup folder whole: Restore needs every file in it. It fits only the Palma it was taken from.

**A Palma that does not start:** no way back into EDL mode is proven for one. That is why the installer never restarts a
Palma it has only partly written. While it is still in EDL mode, choose the same job again, or Restore.

If you unlocked the bootloader with this installer, read
["Is it unlocked?"](../installer/README.md#is-it-unlocked) before you restore the backup made before that.
