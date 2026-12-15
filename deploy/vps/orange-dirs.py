#!/usr/bin/env python3
"""orange-dirs.py <uid> <gid> <mode, octal> <dir>...: each directory made (if missing) and given to uid:gid with mode,
as root, without following a link.

setup.sh runs it for the directories in orange's home: orange owns that home and can put a link or a file where a
directory should be (releases -> /usr/local/sbin, say), and root's install -d, chown and chmod would follow it. Here
every directory is opened with O_NOFOLLOW | O_DIRECTORY and changed through that descriptor, so a link or anything
but a directory is refused (exit 1, with a message), and nothing outside is ever changed. The parent of each
directory must be one an untrusted user cannot swap: the home itself sits in root's /var/lib.
"""
import errno
import os
import stat
import sys


def why(path, err):
    """What stands where a directory should be, in words: a link, a file, nothing (it went), or no access."""
    if err.errno in (errno.ENOENT,):
        return "it went away while it was being made (rerun)"
    if err.errno in (errno.EACCES, errno.EPERM):
        return f"no access ({err.strerror})"
    try:
        st = os.lstat(path)
    except OSError as e:
        return f"cannot look at it ({e.strerror})"
    if stat.S_ISLNK(st.st_mode):
        return "it is a link (remove it and rerun)"
    if not stat.S_ISDIR(st.st_mode):
        return "it is not a directory (remove it and rerun)"
    return err.strerror


def main(argv):
    if len(argv) < 5:
        print("usage: orange-dirs.py <uid> <gid> <mode> <dir>...", file=sys.stderr)
        return 2
    uid, gid, mode = int(argv[1]), int(argv[2]), int(argv[3], 8)
    for path in argv[4:]:
        try:
            os.mkdir(path, 0o700)
        except FileExistsError:
            pass
        except OSError as e:
            print(f"orange-dirs: cannot make {path}: {e.strerror}", file=sys.stderr)
            return 1
        try:
            fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        except OSError as e:
            print(f"orange-dirs: {path}: {why(path, e)}; refusing to touch it", file=sys.stderr)
            return 1
        try:
            os.fchown(fd, uid, gid)
            os.fchmod(fd, mode)
        except OSError as e:
            print(f"orange-dirs: cannot give {path} its owner and mode: {e.strerror}", file=sys.stderr)
            return 1
        finally:
            os.close(fd)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
