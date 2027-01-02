# Security policy

## Reporting a problem

Please report security problems privately, never in a public issue:

- GitHub: the repository's Security tab, "Report a vulnerability" (private advisory), or
- without a GitHub account: the contact form at https://bookedos.dev/contact/ with the topic Security

Include the device, the BookedOS build (Settings > About BookedOS Device), what an attacker could do, and the steps to
reproduce. We read every report, agree a fix and a disclosure date with you, and credit you in the release notes if you
wish.

## Supported releases

The newest release on the [releases page](https://github.com/bookedos/bookedos-palma/releases). It is a test release. Fixes
go into the next one.

## How it stands today

- **Updates are signed.** From 1.0.6 on, the Palma takes an update only from a signed list, checks every file, and never takes an
  older version. 1.0.5 and older have no updater: a newer version is installed with the computer.
- **The bootloader stays unlocked.** BookedOS cannot start on a locked Palma. Anyone who has the device in hand and a
  computer can put other software on it. What is on it stays encrypted with its screen lock.
- **The installer** writes only an image that matches its own list of SHA-256 hashes, and reads every byte back. The list
  is not signed yet: it protects against a damaged download, not against a changed one. Take the kit only from this project.
- **The BookedOS apps** are signed with the project's own release key, certificate SHA-256
  `a0536f3d72da58c7d8469d36e6d44031816ca83477e869cb1f3349a8258acda3`. The apps that come from LineageOS keep its signatures.
- **Backups are not encrypted beyond what the Palma does itself.** A backup folder holds the whole device. Keep it private.
