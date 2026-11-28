"""Run a command on a pseudo-terminal for cleanup-safeguard-test.sh.

Usage: python3 -I pty-run.py <answer> <command> [args...]

scripts/cleanup.sh requires an interactive terminal for its typed confirmation. This runner
gives the command a pty, copies its output to stdout and types <answer> ONLY after the
confirmation prompt has appeared (so a refusal before the prompt never receives input).
Exit status: the command's exit status (128 + signal if it was killed).
"""
import os
import pty
import sys

PROMPT = b"Type the bucket name to continue: "


def main():
    if len(sys.argv) < 3:
        sys.stderr.write("usage: pty-run.py <answer> <command> [args...]\n")
        return 2
    answer = sys.argv[1].encode() + b"\n"
    argv = sys.argv[2:]
    pid, fd = pty.fork()
    if pid == 0:
        try:
            os.execvp(argv[0], argv)
        finally:
            os._exit(127)
    out = sys.stdout.buffer
    tail = b""
    answered = False
    while True:
        try:
            data = os.read(fd, 65536)
        except OSError:
            break
        if not data:
            break
        out.write(data)
        out.flush()
        if not answered:
            tail = (tail + data)[-4096:]
            if PROMPT in tail:
                os.write(fd, answer)
                answered = True
    _, status = os.waitpid(pid, 0)
    if os.WIFEXITED(status):
        return os.WEXITSTATUS(status)
    if os.WIFSIGNALED(status):
        return 128 + os.WTERMSIG(status)
    return 1


if __name__ == "__main__":
    sys.exit(main())
