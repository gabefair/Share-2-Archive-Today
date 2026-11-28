"""YouTube PO Token provider backed by BotGuard running in a headless Android WebView.

YouTube's web clients increasingly require a "proof of origin" token. Minting one means
running Google's BotGuard VM, which needs a real browser environment (DOM, timers), not
just a JS engine. Kotlin's PoTokenMinter loads BotGuard in a hidden WebView, exchanges its
attestation for an integrity token, and mints tokens bound to the content binding yt-dlp
asks for (visitor data, data sync id, or video id).

Only the public PO Token Provider API (yt_dlp.extractor.youtube.pot.provider / utils) is
used. yt-dlp's built-in WebPO cache spec caches the minted tokens.
"""
from __future__ import annotations

from typing import Any, Optional

from yt_dlp.extractor.youtube.pot.provider import (
    PoTokenContext,
    PoTokenProvider,
    PoTokenProviderError,
    PoTokenProviderRejectedRequest,
    PoTokenRequest,
    PoTokenResponse,
    register_preference,
    register_provider,
)
from yt_dlp.extractor.youtube.pot.utils import WEBPO_CLIENTS, get_webpo_content_binding

# Kotlin PoTokenMinter: isAvailable() -> bool, mint(content_binding) -> str (base64url),
# expiresAt() -> int (epoch seconds of the integrity token, 0 if unknown).
_minter: Optional[Any] = None


def set_minter(minter: Any) -> None:
    global _minter
    _minter = minter


def available() -> bool:
    if _minter is None:
        return False
    try:
        return bool(_minter.isAvailable())
    except Exception:
        return False


@register_provider
class AndroidWebViewPTP(PoTokenProvider):
    PROVIDER_NAME = "android-webview-botguard"
    PROVIDER_VERSION = "1.0.0"
    BUG_REPORT_LOCATION = "https://github.com/gabefair/Share-2-Archive-Today/issues"

    _SUPPORTED_CLIENTS = WEBPO_CLIENTS
    _SUPPORTED_CONTEXTS = (PoTokenContext.GVS, PoTokenContext.PLAYER, PoTokenContext.SUBS)
    # BotGuard requests go through the WebView/HttpEngine, which honour none of yt-dlp's
    # proxy, source-address or TLS overrides; such requests are rejected, not leaked.
    _SUPPORTED_EXTERNAL_REQUEST_FEATURES = ()

    def is_available(self) -> bool:
        return available()

    def _real_request_pot(self, request: PoTokenRequest) -> PoTokenResponse:
        binding, _ = get_webpo_content_binding(request)
        if not binding:
            raise PoTokenProviderRejectedRequest("No content binding for this request")
        self.logger.info(
            f"Generating {request.context.value} PO Token for {request.internal_client_name} "
            f"client with BotGuard (WebView)")
        try:
            token = str(_minter.mint(binding))
            expires_at = int(_minter.expiresAt()) or None
        except Exception as e:
            raise PoTokenProviderError(f"BotGuard in WebView failed: {e}", expected=True) from e
        if not token:
            raise PoTokenProviderError("BotGuard returned an empty PO Token", expected=True)
        return PoTokenResponse(po_token=token, expires_at=expires_at)


@register_preference(AndroidWebViewPTP)
def _preference(provider: PoTokenProvider, request: PoTokenRequest) -> int:
    return 100
