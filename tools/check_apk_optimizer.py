"""Check the build-only compressor without shell-dependent Python -c quoting."""
from importlib import metadata, util
from pathlib import Path
import sys


def available(module_directory):
    sys.path.insert(0, str(Path(module_directory).resolve()))
    return util.find_spec("zopfli") is not None and metadata.version("zopfli") == "0.4.1"


if __name__ == "__main__":
    sys.exit(0 if available(sys.argv[1]) else 1)
