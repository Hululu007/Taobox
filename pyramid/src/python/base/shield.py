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


def _get_bridge():
    global _bridge, _bridge_tried
    if _bridge_tried:
        return _bridge
    _bridge_tried = True
    try:
        from com.github.avbox.osc.net import ShieldBridge  # Chaquopy 静态桥
        _bridge = ShieldBridge
    except Exception:
        try:
            import jnius  # 兼容 pyjnius（若运行时提供）
            _bridge = jnius.autoclass('com.github.avbox.osc.net.ShieldBridge')
        except Exception:
            _bridge = None
    return _bridge


# 与 Java ShieldBypass.MARKERS 保持同集
_MARKERS = [
    'browser verification', 'cf-browser-verification', 'cf_chl', 'just a moment',
    'checking your browser', 'ddos-guard', '安全验证', '浏览器验证', '人机验证', 'captcha',
]

_SHIELD_CODES = (403, 503, 412, 429)


def looks_like_shield(status, body):
    """盾特征判定：限频码 + 特征串或空体。"""
    try:
        if int(status) not in _SHIELD_CODES:
            return False
    except Exception:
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


def fetch_with_shield(url, headers=None, cookies=None, params=None, timeout=15,
                      verify=True, stream=False, allow_redirects=True):
    """requests.get 的过盾包装：先正常请求，撞盾自动求解重试。返回 requests Response。"""
    import requests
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

    # 撞盾：求解（页面 cookie 与 URL 绑定，必须用同一 URL）
    cookie = solve_shield(rsp.url if rsp.url else url)
    if not cookie:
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
        return retry
    except Exception:
        return rsp
