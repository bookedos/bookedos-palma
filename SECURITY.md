# Security policy

## Reporting a problem

Please report security problems privately, never in a public issue:

- GitHub: the repository's Security tab, "Report a vulnerability" (private advisory), or
- without a GitHub account: the contact form at https://bookedos.dev/contact/ with the topic Security

Include the device, the BookedOS build (Settings > About BookedOS Device), what an attacker could do, and the steps to
reproduce. We read every report, agree a fix and a disclosure date with you, and credit you in the release notes if you
wish.

## Supported releases

There is no release for the Boox Palma yet. Fixes go into this repository.

## How it stands today

- **No updates on the device.** BookedOS for the Palma has no updater. A newer version is installed with the computer.
- **The bootloader stays unlocked.** BookedOS cannot start on a locked Palma. Anyone who has the device in hand and a
  computer can put other software on it. What is on it stays encrypted with its screen lock.
- **The installer** writes only an image that matches its own list of SHA-256 hashes, and reads every byte back. The list
  is not signed yet: it protects against a damaged download, not against a changed one. Take the kit only from this project.
- **Backups are not encrypted beyond what the Palma does itself.** A backup folder holds the whole device. Keep it private.
