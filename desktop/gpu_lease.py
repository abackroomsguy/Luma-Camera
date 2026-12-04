"""One CUDA operation across the camera and gallery services on this host."""
from contextlib import contextmanager
import fcntl
import os
from pathlib import Path
import tempfile
import time


@contextmanager
def claim_gpu(check=lambda: None):
    root = os.getenv("XDG_RUNTIME_DIR")
    path = (Path(root)/"luma-gpu.lock" if root else
            Path(tempfile.gettempdir())/f"luma-gpu-{os.getuid()}.lock")
    fd = os.open(path, os.O_CREAT | os.O_RDWR | os.O_CLOEXEC | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd,"r+") as lock:
        while True:
            check()
            try:
                fcntl.flock(lock,fcntl.LOCK_EX | fcntl.LOCK_NB)
                break
            except BlockingIOError:
                time.sleep(.15)
        yield
