"""Extractors for pages the vendored yt-dlp does not recognise yet.

Each one matches a narrow URL shape and is only tried for URLs it claims, so an upstream
fix simply makes it unused. yt-dlp falls through to Generic for these pages otherwise,
which cannot see media that is only referenced from inline JSON.
"""
from __future__ import annotations

import json
import re
import urllib.parse
from typing import Optional

from yt_dlp.extractor.common import InfoExtractor
from yt_dlp.utils import ExtractorError, int_or_none


class S2aNprStoryIE(InfoExtractor):
    """NPR stories with "nx-s1-…" ids; yt-dlp's NprIE only matches numeric story ids.

    The story's audio is linked from the page's player JSON as "audioUrl".
    """

    IE_NAME = "npr:story"
    _VALID_URL = r"https?://(?:www\.)?npr\.org/(?:sections/[^/]+/)?\d{4}/\d{2}/\d{2}/(?P<id>nx-s\d+-\d+)"

    def _real_extract(self, url):
        story_id = self._match_id(url)
        webpage = self._download_webpage(url, story_id)
        audio_urls = []
        for raw in re.findall(r'"audioUrl"\s*:\s*("(?:[^"\\]|\\.)*")', webpage):
            try:
                audio_url = json.loads(raw)
            except ValueError:
                continue
            if audio_url.startswith("http") and audio_url not in audio_urls:
                audio_urls.append(audio_url)
        if not audio_urls:
            raise ExtractorError("No playable video found on this page (NPR story without audio)", expected=True)

        audio_url = audio_urls[0]
        query = urllib.parse.parse_qs(urllib.parse.urlparse(audio_url).query)
        return {
            "id": story_id,
            "title": self._og_search_title(webpage, default=None) or self._html_extract_title(webpage),
            "description": self._og_search_description(webpage, default=None),
            "thumbnail": self._og_search_thumbnail(webpage, default=None),
            "duration": int_or_none(_first(query, "d")),
            "formats": [{
                "format_id": "mp3",
                "url": audio_url,
                "ext": "mp3",
                "vcodec": "none",
                "acodec": "mp3",
                "filesize": int_or_none(_first(query, "size")),
            }],
        }


def _first(query: dict, key: str) -> Optional[str]:
    values = query.get(key)
    return values[0] if values else None


EXTRACTORS = (S2aNprStoryIE,)


def match(url: str):
    """The extractor class that claims [url], or None."""
    return next((ie for ie in EXTRACTORS if ie.suitable(url)), None)
