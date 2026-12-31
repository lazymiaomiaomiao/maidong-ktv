#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""麦动KTV 歌曲源取址代理池（PC 端独立验证/应急取址工具）。

原理与 App 内 com.local.ktv.SourceProxyPool 一致：
  源站按出口 IP 做试用限流，本机 IP 拿到真歌约 10 分钟/2 次后被 403；
  换一个干净出口 IP 的 HTTP 代理即可拿到 limit=2000 的稳定额度。
  i.php 取到的 token 是全站固定值，do.php 才是按 IP 计数的接口；
  取到的 .ts 地址在 CDN 上，下载阶段直连即可。

用法：
  python tools/ktv_source_proxy.py 7550591             # 取一首歌的播放地址并校验 CDN 可下载
  python tools/ktv_source_proxy.py 7550591 --refresh   # 先抓公开代理列表并现场验证补充
  python tools/ktv_source_proxy.py 7550591 7332835 --download-check
"""
import argparse, hashlib, json, os, random, re, socket, sys, time, urllib.request, urllib.error, concurrent.futures

APP_ID = "d4eeacc6cec3434fbc8c41608a3056a0"
APP_KEY = "024210cba40d4385a93e6c2d3249bfb5"
SDK_KEY = "19042303a8374f67ae3fe1e25c97936f"
VN = "4.1.3.03281430"
HOST = "http://e.ac19.cn"
MAC = "9658dd1eafa73a55"
SN = "0000037bb640"

FEEDS = [
    "https://cdn.jsdelivr.net/gh/TheSpeedX/PROXY-List@master/http.txt",
    "https://cdn.jsdelivr.net/gh/monosans/proxy-list@main/proxies/http.txt",
    "https://cdn.jsdelivr.net/gh/proxifly/free-proxy-list@main/proxies/all/data.txt",
    "https://www.proxy-list.download/api/v1/get?type=http",
    "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/http.txt",
]
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ASSET = os.path.join(ROOT, "app", "src", "main", "assets", "mobile", "source_proxies.txt")

def md5(s): return hashlib.md5(s.encode()).hexdigest()

def signed_do_url(musicno, resolution="720", token=None):
    ts = int(time.time())
    raw = ("appid=%s&device=%s_%s&ish265=0&ls=1&musicno=%s&resolution=%s&sn=%s&time=%d&token=%s"
           % (APP_ID, MAC, SN, musicno, resolution, SN, ts, token))
    return "%s/music/do.php?%s&sign=%s" % (HOST, raw, md5(raw + SDK_KEY))

def get_token():
    ts = int(time.time())
    raw = "appid=%s&mac=%s_%s&sn=%s&time=%d&ver=2.0&vn=%s" % (APP_ID, MAC, SN, SN, ts, VN)
    url = "%s/i.php?%s&sign=%s" % (HOST, raw, md5(raw + APP_KEY))
    with urllib.request.urlopen(urllib.request.Request(url, headers={"Accept": "*/*"}), timeout=8) as r:
        body = r.read().decode("utf-8", "replace")
    return json.loads(body[body.find("{"):])["token"]

_token_cache = {"v": None}
def token():
    if not _token_cache["v"]:
        _token_cache["v"] = get_token()
    return _token_cache["v"]

def load_proxies():
    out = []
    paths = []
    env_file = os.environ.get("KTV_PROXY_FILE")
    if env_file: paths.append(env_file)
    paths += [ASSET, os.path.join(ROOT, "tools", "_probe", "proxies_ok.jsonl")]
    for path in paths:
        if not os.path.isfile(path): continue
        for line in open(path, encoding="utf-8", errors="ignore"):
            line = line.strip()
            if not line or line.startswith("#"): continue
            if line.startswith("{"):
                try: line = json.loads(line).get("proxy", "")
                except Exception: continue
            line = line.split("#")[0].strip()
            if re.match(r"^[0-9A-Za-z_.-]+:\d{1,5}$", line) and line not in out:
                out.append(line)
    return out

def filter_public(lines):
    out = []
    for line in lines:
        line = line.strip()
        if not re.match(r"^\d+\.\d+\.\d+\.\d+:\d+$", line): continue
        ip = line.split(":")[0]
        if ip.startswith(("10.", "127.", "192.168.", "169.254.", "0.")): continue
        if line not in out: out.append(line)
    return out

def fetch_feeds():
    found = []
    for feed in FEEDS:
        try:
            req = urllib.request.Request(feed, headers={"User-Agent": "Mozilla/5.0", "Accept": "*/*"})
            with urllib.request.urlopen(req, timeout=6) as r:
                text = r.read(1_500_000).decode("utf-8", "replace")
            lines = filter_public(text.splitlines())
            print("feed %s -> %d" % (feed.split("/")[2], len(lines)), file=sys.stderr)
            found += lines
        except Exception as e:
            print("feed %s failed: %s" % (feed.split("/")[2], str(e)[:60]), file=sys.stderr)
    return list(dict.fromkeys(found))

def via_proxy(proxy, url, timeout=7):
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({"http": "http://" + proxy, "https": "http://" + proxy}))
    try:
        with opener.open(urllib.request.Request(url, headers={"Accept": "*/*"}), timeout=timeout) as r:
            return r.status, r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")
    except Exception as e:
        return 0, "%s: %s" % (type(e).__name__, str(e)[:80])

def parse_do(body, musicno):
    start = body.find("{")
    if start < 0: return None
    try: j = json.loads(body[start:])
    except Exception: return None
    if j.get("code") != 200: return None
    data = j.get("data") or ""
    if not data.startswith(("http://", "https://")): return None
    low = data.lower()
    if any(x in low for x in ("wb66", "ai679.cn", "ac16.vip", "my_ad_video", "/ad/")): return None
    host = low.split("://", 1)[-1].split("/", 1)[0].split(":", 1)[0]
    if not (host == "ktvsky.com" or host.endswith(".ktvsky.com") or host == "origjoy.com" or host.endswith(".origjoy.com")):
        return None
    name = low.split("?")[0].rsplit("/", 1)[-1]
    if name.endswith(".ts") and name[:-3] != str(musicno).lower(): return None
    return data, j.get("limit", 0)

def resolve_once(proxy, musicno, timeout=7):
    url = signed_do_url(musicno, token=token())
    st, body = via_proxy(proxy, url, timeout)
    if st != 200: return None
    got = parse_do(body, musicno)
    return (proxy, got[0], got[1]) if got else None

def resolve(musicno, proxies, refresh=False):
    tried = set()
    def pick(cands):
        for p in cands:
            if p not in tried:
                tried.add(p); return p
        return None
    p = pick(proxies)
    while p:
        r = resolve_once(p, musicno)
        if r: return r
        p = pick(proxies)
    if refresh:
        fresh = [x for x in fetch_feeds() if x not in tried]
        random.shuffle(fresh)
        with concurrent.futures.ThreadPoolExecutor(max_workers=24) as ex:
            futs = {ex.submit(resolve_once, fp, musicno): fp for fp in fresh[:300]}
            for f in concurrent.futures.as_completed(futs):
                try: r = f.result()
                except Exception: r = None
                if r:
                    for x in futs: x.cancel()
                    return r
    return None

def check_download(url):
    req = urllib.request.Request(url, headers={"Accept": "*/*", "Range": "bytes=0-2047"})
    with urllib.request.urlopen(req, timeout=25) as r:
        data = r.read()
        return r.status, r.headers.get("Content-Range"), len(data)

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("musicnos", nargs="+")
    ap.add_argument("--refresh", action="store_true")
    ap.add_argument("--download-check", action="store_true")
    args = ap.parse_args()
    proxies = load_proxies()
    random.shuffle(proxies)
    for mno in args.musicnos:
        r = resolve(mno, proxies, refresh=args.refresh)
        if not r:
            print("[FAIL] %s 所有候选代理均失败" % mno); sys.exit(2)
        proxy, url, limit = r
        print("[OK] %s via %s limit=%s URL=%s" % (mno, proxy, limit, url))
        if args.download_check:
            try:
                st, cr, n = check_download(url)
                print("     CDN HTTP %s %s (%d bytes) %s" % (st, cr, n, "REAL" if n > 0 else "EMPTY"))
            except Exception as e:
                print("     CDN check failed: %s" % e); sys.exit(3)

if __name__ == "__main__":
    main()