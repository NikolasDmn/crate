"""Keep keys out of error messages. Some servers only take them in the URL,
and HTTP errors quote the URL."""

from __future__ import annotations

import re

# Maloja's key; Subsonic's token, salt and password.
_QUERY = re.compile(r"([?&](?:key|apikey|api_key|t|s|p)=)[^&\s'\"]+", re.I)


def redact(text: object) -> str:
    return _QUERY.sub(r"\1<hidden>", str(text))
