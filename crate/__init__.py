from importlib.metadata import PackageNotFoundError, version

try:
    __version__ = version("crate")
except PackageNotFoundError:
    __version__ = "0.0.0+unknown"

import logging

# httpx logs every request URL at INFO, and some of ours carry keys.
logging.getLogger("httpx").setLevel(logging.WARNING)
