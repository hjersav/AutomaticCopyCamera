"""Short-lived internet-pairing rendezvous. Key agreement stays on the devices."""
import hmac
import re
import secrets
import time
from collections import deque

from aiohttp import web

VALUE = re.compile(r"[A-Za-z0-9_-]+")
TTL = 300


def value(data, field, lower, upper=None):
    field = data.get(field)
    if (not isinstance(field, str) or not lower <= len(field) <= (upper or lower)
            or not VALUE.fullmatch(field)):
        raise web.HTTPBadRequest()
    return field


def install_routes(app, deployment_key):
    invitations = {}
    codes = {}
    joins = deque(maxlen=60)

    def authorize(request, key):
        received = request.headers.get("Authorization", "").encode()
        if not hmac.compare_digest(received, f"Bearer {key}".encode()):
            raise web.HTTPUnauthorized()

    def expire():
        now = time.monotonic()
        for invite_id, invite in list(invitations.items()):
            if invite["expires"] <= now:
                del invitations[invite_id]
                codes.pop(invite["code"], None)

    def lookup(request):
        expire()
        invite = invitations.get(request.match_info["invite"])
        if invite is None:
            raise web.HTTPNotFound()
        return invite

    async def body(request):
        try:
            data = await request.json()
        except (ValueError, TypeError):
            raise web.HTTPBadRequest() from None
        if not isinstance(data, dict):
            raise web.HTTPBadRequest()
        return data

    async def create(request):
        authorize(request, deployment_key)
        commitment = value(await body(request), "commit", 43)
        expire()
        if len(invitations) >= 128:
            raise web.HTTPServiceUnavailable()
        code = f"{secrets.randbelow(1_000_000):06d}"
        while code in codes:
            code = f"{secrets.randbelow(1_000_000):06d}"
        invite_id = secrets.token_urlsafe(18)
        codes[code] = invite_id
        invitations[invite_id] = {
            "desktop_commit": commitment, "expires": time.monotonic() + TTL, "code": code,
        }
        return web.json_response({"invite": invite_id, "code": code}, status=201)

    async def join(request):
        data = await body(request)
        locate = value(data, "locate", 6, 24)
        claim = value(data, "claim", 43)
        commitment = value(data, "commit", 43)
        if len(locate) == 6:
            now = time.monotonic()
            if len(joins) == joins.maxlen and now - joins[0] < 60:
                raise web.HTTPTooManyRequests()
            joins.append(now)
        expire()
        invite_id = codes.get(locate) if len(locate) == 6 else locate
        invite = invitations.get(invite_id)
        if invite is None:
            raise web.HTTPNotFound()
        if invite.get("claim") not in (None, claim):
            raise web.HTTPConflict()
        if "phone_commit" in invite and invite["phone_commit"] != commitment:
            raise web.HTTPConflict()
        invite.update(claim=claim, phone_commit=commitment)
        return web.json_response({"invite": invite_id, "commit": invite["desktop_commit"]})

    async def desktop(request):
        authorize(request, deployment_key)
        invite = lookup(request)
        if request.method == "GET":
            return web.json_response({key: invite[key] for key in (
                "phone_commit", "phone_hello", "phone_confirm", "phone_canceled"
            ) if key in invite})
        if request.method == "DELETE":
            if "grant" not in invite:
                invite["rejected"] = True
            codes.pop(invite["code"], None)
            return web.Response(status=204)
        data = await body(request)
        if "phone_commit" not in invite or invite.get("rejected"):
            raise web.HTTPConflict()
        if "hello" in data:
            field, item = "desktop_hello", value(data, "hello", 32, 1024)
        else:
            if "phone_confirm" not in invite:
                raise web.HTTPConflict()
            field, item = "grant", value(data, "grant", 32, 4096)
        if field in invite and invite[field] != item:
            raise web.HTTPConflict()
        invite[field] = item
        if field == "grant":
            codes.pop(invite["code"], None)
        return web.Response(status=204)

    async def phone(request):
        invite = lookup(request)
        if "claim" not in invite:
            raise web.HTTPUnauthorized()
        authorize(request, invite["claim"])
        if invite.get("rejected"):
            raise web.HTTPGone()
        if request.method == "GET":
            return web.json_response({key: invite[key] for key in ("desktop_hello", "grant")
                                      if key in invite})
        data = await body(request)
        if data.get("cancel") is True and "grant" not in invite:
            invite["phone_canceled"] = True
            return web.Response(status=204)
        if "desktop_hello" not in invite or invite.get("phone_canceled"):
            raise web.HTTPConflict()
        for field, source, low, high in (("phone_hello", "hello", 32, 1024),
                                         ("phone_confirm", "confirm", 43, 43)):
            if source in data:
                item = value(data, source, low, high)
                if field in invite and item != invite[field]:
                    raise web.HTTPConflict()
                invite[field] = item
        return web.Response(status=204)

    async def landing(request):
        return web.Response(text=LANDING, content_type="text/html", headers={
            "Cache-Control": "no-store", "Referrer-Policy": "no-referrer",
            "X-Content-Type-Options": "nosniff",
        })

    app.router.add_post("/v1/invites", create)
    app.router.add_post("/v1/invites/join", join)
    for method in ("GET", "POST", "DELETE"):
        app.router.add_route(method, "/v1/invites/{invite}/desktop", desktop)
    for method in ("GET", "POST"):
        app.router.add_route(method, "/v1/invites/{invite}/phone", phone)
    app.router.add_get("/join", landing)


LANDING = """<!doctype html><html lang="en"><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Automatic Copy Camera invite</title>
<h1>Automatic Copy Camera</h1><p>Open this invite on your Android phone.</p>
<p><a id="open" hidden>Open in Automatic Copy Camera</a></p>
<p>If your browser cannot open the app, copy this address and paste it under Pair over internet.</p>
<script>
const anchor = document.getElementById("open");
if (/^#acc1\\.[A-Za-z0-9_-]{24}\\.[A-Za-z0-9_-]{43}$/.test(location.hash)) {
  anchor.href = "intent://pair?url=" + encodeURIComponent(location.href) +
    "#Intent;scheme=acc;package=io.github.automaticcopycamera;end";
  anchor.hidden = false;
}
</script></html>"""
