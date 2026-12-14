#coding=utf-8
"""
通用过盾（Python 端）：py 源请求走 socket 层（requests），不过 OkHttp，
Java 侧 ShieldBypass 拦截器对它们无效——这里做 py 侧等价逻辑：

1. 检测盾特征（403/503/412/429 + 特征串或空体）
2. 回调 Java WebView 离屏求解（真浏览器环境执行 challenge），拿通行 cookie
3. 注入 cookie 重试一次

零站点规则：对"JS challenge + cookie 通行"型盾通用。回调通过 Chaquopy 静态桥。
"""
import json

# Java 桥延迟加载（Chaquopy 环境才有；桌面调试自动降级为"不过盾"）
_bridge = None
_bridge_tried = False
_diag_ok = False


def _diag(msg):
    """诊断日志：经 Java 桥写 diag.log，失败静默（桌面调试）。"""
    global _diag_ok
    if not _diag_ok:
        return
    try:
        _bridge.diag('py: ' + msg)
    except Exception:
        pass


def _get_bridge():
    global _bridge, _bridge_tried, _diag_ok
    if _bridge_tried:
        return _bridge
    _bridge_tried = True
    try:
        from com.github.avbox.osc.net import ShieldBridge  # Chaquopy 静态桥
        _bridge = ShieldBridge
        _diag_ok = True
        _diag('bridge loaded ok')
    except Exception as e:
        try:
            import jnius  # 兼容 pyjnius（若运行时提供）
            _bridge = jnius.autoclass('com.github.avbox.osc.net.ShieldBridge')
            _diag_ok = True
            _diag('bridge loaded via pyjnius')
        except Exception as e2:
            _bridge = None
            _diag('bridge load failed: ' + repr(e)[:80] + ' / ' + repr(e2)[:80])
    return _bridge


# 与 Java ShieldBypass.MARKERS 保持同集
_MARKERS = [
    'browser verification', 'cf-browser-verification', 'cf_chl', 'just a moment',
    'checking your browser', 'ddos-guard', '安全验证', '浏览器验证', '人机验证', 'captcha',
]

_SHIELD_CODES = (403, 503, 412, 429)


def looks_like_shield(status, body):
    """盾特征判定：限频码+特征串/空体，或 200 空体（HTML 详情页不可能空=异常）。"""
    try:
        code = int(status)
    except Exception:
        return False
    if code == 200:
        return not body  # 200 空响应体：网页爬取场景必是异常（盾空页/掐流）
    if code not in _SHIELD_CODES:
        return False
    if not body:
        return True
    s = str(body)[:4096].lower()
    return any(m in s for m in _MARKERS)


def solve_shield(url):
    """回调 Java WebView 求解，返回通行 cookie 字符串（或 None）。"""
    bridge = _get_bridge()
    if bridge is None:
        return None
    try:
        cookie = bridge.solve(url)
        return cookie if cookie else None
    except Exception:
        return None


def _merge_cookies(existing, cookie):
    merged = dict(existing or {})
    for kv in cookie.split(';'):
        kv = kv.strip()
        if '=' in kv:
            k, v = kv.split('=', 1)
            merged[k] = v
    return merged


def install_global():
    """全局 requests 过盾钩子：patch Session.request，覆盖所有 py 源的所有请求
    （无论源是否走 base Spider.fetch——立播等 Guard 加固源自带请求实现也逃不掉）。
    stream=True（分片流式下载）跳过，避免干扰下载流。幂等。"""
    import requests

    if getattr(requests.Session, '_shield_patched', False):
        return
    orig = requests.Session.request

    def patched(self, method, url, **kw):
        rsp = orig(self, method, url, **kw)
        try:
            if kw.get('stream') or not isinstance(getattr(rsp, 'status_code', None), int):
                return rsp
            body = ''
            try:
                body = rsp.text[:4096]
            except Exception:
                pass
            if not looks_like_shield(rsp.status_code, body):
                return rsp
            _diag('global hit %s code=%s bodyLen=%s url=%s' % (method, rsp.status_code, len(body), str(url)[:80]))
            cookie = solve_shield(getattr(rsp, 'url', None) or url)
            if not cookie:
                _diag('global solve failed')
                return rsp
            kw2 = dict(kw)
            kw2['cookies'] = _merge_cookies(kw.get('cookies'), cookie)
            retry = orig(self, method, url, **kw2)
            _diag('global retry code=%s len=%s' % (retry.status_code, len(getattr(retry, 'text', '') or '') if not kw.get('stream') else -1))
            return retry
        except Exception as e:
            _diag('global hook error ' + repr(e)[:100])
            return rsp

    requests.Session.request = patched
    requests.Session._shield_patched = True
    _diag('global patch installed')


def fetch_with_shield(url, headers=None, cookies=None, params=None, timeout=15,
                      verify=True, stream=False, allow_redirects=True):
    """requests.get 的过盾包装：先正常请求，撞盾自动求解重试。返回 requests Response。"""
    import requests
    _get_bridge()
    _diag('fetch ' + url[:80])
    rsp = requests.get(url, params=params, cookies=cookies, headers=headers,
                       timeout=timeout, verify=verify, stream=stream,
                       allow_redirects=allow_redirects)
    if stream:
        return rsp
    body = ''
    try:
        body = rsp.text[:4096]
    except Exception:
        pass
    if not looks_like_shield(rsp.status_code, body):
        return rsp

    _diag('shield hit code=%s bodyLen=%s url=%s' % (rsp.status_code, len(body), url[:80]))
    # 撞盾：求解（页面 cookie 与 URL 绑定，必须用同一 URL）
    cookie = solve_shield(rsp.url if rsp.url else url)
    if not cookie:
        _diag('solve failed / no cookie')
        return rsp

    merged = dict(cookies or {})
    for kv in cookie.split(';'):
        kv = kv.strip()
        if '=' in kv:
            k, v = kv.split('=', 1)
            merged[k] = v
    try:
        retry = requests.get(url, params=params, cookies=merged, headers=headers,
                             timeout=timeout, verify=verify, stream=stream,
                             allow_redirects=allow_redirects)
        retry.encoding = 'utf-8'
        _diag('retry after solve code=%s len=%s' % (retry.status_code, len(retry.text or '')))
        return retry
    except Exception as e:
        _diag('retry error ' + repr(e)[:80])
        return rsp
