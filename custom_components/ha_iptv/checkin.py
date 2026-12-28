"""The sticks check in here themselves, so sync does not depend on Home Assistant being able to find them.

``POST /api/ha_iptv/checkin`` is signed with the stick's pairing token (the token itself is never sent):
``X-HaIptv-Sig = HMAC-SHA256(token, body)``. The answer is signed over ``nonce + answer`` so the stick only
takes history from the Home Assistant it was paired with.
"""
from __future__ import annotations

import hashlib
import hmac
import json

from aiohttp import web
from homeassistant.components.http import HomeAssistantView
from homeassistant.core import HomeAssistant

from .const import CONF_TOKEN, DOMAIN

SIG_HEADER = "X-HaIptv-Sig"
MAX_BODY = 1024 * 1024


def sign(token: str, data: bytes) -> str:
    return hmac.new(token.encode(), data, hashlib.sha256).hexdigest()


class CheckinView(HomeAssistantView):
    url = "/api/ha_iptv/checkin"
    name = "api:ha_iptv:checkin"
    requires_auth = False          # the signature below is the authentication

    def __init__(self, hass: HomeAssistant) -> None:
        self.hass = hass

    async def post(self, request: web.Request) -> web.Response:
        if (request.content_length or 0) > MAX_BODY:
            return web.Response(status=413)
        raw = await request.read()
        sig = request.headers.get(SIG_HEADER, "")
        hub = self.hass.data.get(DOMAIN, {}).get("hub")
        coord = None
        if hub and sig.isascii():
            coord = next((c for c in hub.coords.values()
                          if hmac.compare_digest(sign(c.entry.data[CONF_TOKEN], raw), sig)), None)
        if coord is None:
            return web.Response(status=401)
        try:
            body = json.loads(raw)
            reply = await hub.async_checkin(coord, body)
        except (ValueError, TypeError, AttributeError, KeyError):
            return web.Response(status=400)
        out = json.dumps(reply).encode()
        nonce = str(body.get("nonce", "")).encode()
        return web.Response(body=out, content_type="application/json",
                            headers={SIG_HEADER: sign(coord.entry.data[CONF_TOKEN], nonce + out)})
