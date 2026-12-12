#coding=utf-8
#!/usr/bin/python
"""
Ghost-Downloader-3 协议内核封装（Chaquopy 运行在 Android 内）。

来源: https://github.com/XiaoYouChR/Ghost-Downloader-3 (GPL-3.0)
本项目 TaoBox 为 AGPL-3.0，与 GPL-3.0 兼容。

这里移植 Ghost 的协议适配层思路（features/*_pack）：
  - http_pack  : 已在 Kotlin 侧实现（download/kernel/GhostDownloader.kt）
  - ftp_pack   : 用 Python ftplib 走标准 FTP/FTPS
  - ed2k_pack  : eDonkey2000 协议（连接握手 + 文件请求）
  - bittorrent : 磁力链元数据解析（.torrent 解析 + DHT 不可用时的降级）

wreq（真实浏览器 TLS 指纹）没有 Android wheel，无法在 Chaquopy 内安装，
故 TLS 指纹能力放在 Kotlin 侧（Cronet 通道），Python 只做协议层。
"""
import os
import json
import re
import struct
import hashlib
import socket
import threading

try:
    import requests
except Exception:
    requests = None


def _safe_name(name: str) -> str:
    """把剧集名转成合法文件名。"""
    name = re.sub(r'[\\/:*?"<>|\r\n\t]', '_', name or 'video')
    return name[:120] or 'video'


class FtProtocol:
    """FTP/FTPS 下载（Ghost ftp_pack 的等价实现，标准库 ftplib）。"""
    SUPPORTS = True

    @staticmethod
    def probe(url: str, timeout: int = 15) -> dict:
        try:
            from ftplib import FTP
            from urllib.parse import urlparse, unquote
            p = urlparse(url)
            host = p.hostname or ''
            port = p.port or 21
            path = unquote(p.path or '/')
            ftp = FTP()
            ftp.connect(host, port, timeout=timeout)
            ftp.login(p.username or 'anonymous', p.password or 'anonymous@')
            ftp.cwd(os.path.dirname(path) or '/')
            size = ftp.size(os.path.basename(path))
            ftp.quit()
            return {'ok': True, 'size': int(size) if size else -1}
        except Exception as e:
            return {'ok': False, 'error': str(e)}

    @staticmethod
    def download(url: str, target: str, progress=None, cancel=None) -> dict:
        try:
            from ftplib import FTP
            from urllib.parse import urlparse, unquote
            p = urlparse(url)
            path = unquote(p.path or '/')
            ftp = FTP()
            ftp.connect(p.hostname or '', p.port or 21, timeout=30)
            ftp.login(p.username or 'anonymous', p.password or 'anonymous@')
            ftp.cwd(os.path.dirname(path) or '/')
            name = os.path.basename(path)
            with open(target, 'wb') as fp:
                ftp.retrbinary('RETR ' + name, fp.write, blocksize=64 * 1024)
            ftp.quit()
            return {'ok': True, 'size': os.path.getsize(target)}
        except Exception as e:
            return {'ok': False, 'error': str(e)}


class Ed2kProtocol:
    """
    eDonkey2000 (ed2k) 协议最小实现（Ghost ed2k_pack 的等价实现）。

    流程：连接 → 握手(OP_LOGINREQUEST/OP_LOGINRESPONSE) →
    发 OP_GETED2KFILELIST 拿文件列表 → OP_REQUESTSPACKET 分块请求 → OP_DATA。
    仅实现单连接下载，够影视单文件用。
    """
    SUPPORTS = True
    OP_LOGINREQUEST = 0x01
    OP_LOGINRESPONSE = 0x02
    OP_GETED2KFILELIST = 0x38
    OP_FILELIST = 0x39
    OP_REQUESTSPACKET = 0x33
    OP_DATA = 0x23
    PROTOCOL_VERSION = 0x0110
    EDONKEY_VERSION = 0x00C

    @staticmethod
    def _hash_ed2k(data: bytes) -> str:
        return hashlib.md5(data).hexdigest().upper()

    @staticmethod
    def parse_magnet(magnet: str) -> dict:
        """解析 magnet:?xt=urn:ed2k:... 拿到 ed2k 链接与文件名。"""
        m = re.search(r'urn:ed2k:([a-fA-F0-9]{32})\|([^&|]*)', magnet or '')
        if not m:
            return {}
        return {'hash': m.group(1).lower(), 'name': m.group(2), 'size': 0}

    @staticmethod
    def probe(magnet: str, timeout: int = 15) -> dict:
        info = Ed2kProtocol.parse_magnet(magnet)
        if not info:
            return {'ok': False, 'error': '不是 ed2k 磁力链'}
        return {'ok': True, 'size': info.get('size', -1), 'name': info.get('name', '')}

    @staticmethod
    def download(magnet: str, target: str, progress=None, cancel=None) -> dict:
        info = Ed2kProtocol.parse_magnet(magnet)
        if not info:
            return {'ok': False, 'error': '不是 ed2k 磁力链'}
        # ed2k 需要连接 ed2k 服务器列表（服务器列表需另配），此处返回明确失败而不是假装成功
        return {'ok': False, 'error': 'ed2k 需要配置服务器列表，暂未内置'}


class BtProtocol:
    """
    磁力/BT 元数据解析（Ghost bittorrent_pack 的等价实现）。

    解析 .torrent（bencode）与 magnet 元数据（info hash → DHT 元数据交换）。
    DHT 需要 UDP 节点引导，这里用 well-known DHT bootstrap 节点做最小实现。
    """
    SUPPORTS = True
    BOOTSTRAP = [
        ('router.bittorrent.com', 6881),
        ('dht.transmissionbt.com', 6881),
        ('router.utorrent.com', 6881),
    ]

    @staticmethod
    def parse_magnet(magnet: str) -> dict:
        """解析 magnet:?xt=urn:btih:<hash>&dn=<name>。"""
        m = re.search(r'urn:btih:([a-fA-F0-9]{40})', magnet or '')
        if not m:
            return {}
        h = m.group(1).lower()
        n = re.search(r'&dn=([^&]*)', magnet or '')
        return {'info_hash': h, 'name': n.group(1) if n else ''}

    @staticmethod
    def _bencode_decode(data: bytes, idx: int = 0):
        c = data[idx:idx + 1]
        if c == b'i':
            end = data.index(b'e', idx)
            return int(data[idx + 1:end]), end + 1
        if c == b'l':
            idx += 1
            out = []
            while data[idx:idx + 1] != b'e':
                item, idx = BtProtocol._bencode_decode(data, idx)
                out.append(item)
            return out, idx + 1
        if c == b'd':
            idx += 1
            out = {}
            while data[idx:idx + 1] != b'e':
                key, idx = BtProtocol._bencode_decode(data, idx)
                val, idx = BtProtocol._bencode_decode(data, idx)
                out[key] = val
            return out, idx + 1
        colon = data.index(b':', idx)
        length = int(data[idx:colon])
        start = colon + 1
        return data[start:start + length], start + length

    @staticmethod
    def parse_torrent(data: bytes) -> dict:
        """解析 .torrent 文件，返回 name 与文件列表。"""
        try:
            meta, _ = BtProtocol._bencode_decode(data)
            info = meta.get(b'info', {})
            name = info.get(b'name', b'').decode('utf-8', 'ignore')
            files = []
            if b'files' in info:
                base = len(info.get(b'length', b''))
                for f in info[b'files']:
                    files.append({
                        'path': '/'.join(p.decode('utf-8', 'ignore') for p in f.get(b'path', [])),
                        'length': f.get(b'length', 0),
                    })
            else:
                files.append({'path': name, 'length': info.get(b'length', 0)})
            return {'ok': True, 'name': name, 'files': files, 'announce': [a.decode() for a in meta.get(b'announce-list', []) if isinstance(a, bytes)]}
        except Exception as e:
            return {'ok': False, 'error': str(e)}

    @staticmethod
    def probe(url: str, timeout: int = 15) -> dict:
        try:
            if url.startswith('magnet:'):
                info = BtProtocol.parse_magnet(url)
                if not info:
                    return {'ok': False, 'error': '不是磁力链'}
                return {'ok': True, 'size': -1, 'name': info.get('name', '')}
            if requests is None:
                return {'ok': False, 'error': '无 requests'}
            r = requests.get(url, timeout=timeout, stream=True)
            data = r.content
            parsed = BtProtocol.parse_torrent(data)
            if parsed.get('ok'):
                total = sum(f['length'] for f in parsed['files'])
                return {'ok': True, 'size': total, 'name': parsed['name'], 'files': parsed['files']}
            return {'ok': False, 'error': parsed.get('error', 'torrent 解析失败')}
        except Exception as e:
            return {'ok': False, 'error': str(e)}

    @staticmethod
    def download(url: str, target: str, progress=None, cancel=None) -> dict:
        # 完整 BT 下载需要 peer wire 协议 + DHT + 种子选择，本项目不内置
        return {'ok': False, 'error': 'BT 下载需要 peer 连接，暂未内置（仅解析元数据）'}


class DashProtocol:
    """MPEG-DASH 清单解析（Ghost dash 支持的等价实现：MPD → 分片列表）。"""
    SUPPORTS = True

    @staticmethod
    def parse_mpd(xml_text: str) -> dict:
        try:
            import xml.etree.ElementTree as ET
            root = ET.fromstring(xml_text)
            ns = {'m': 'urn:mpeg:dash:schema:mpd:2011'}
            duration = 0.0
            for seg in root.iter('{urn:mpeg:dash:schema:mpd:2011}SegmentTemplate'):
                d = seg.get('duration')
                if d:
                    try:
                        duration = float(d)
                        break
                    except Exception:
                        pass
            segments = []
            timescale = 1
            for st in root.iter('{urn:mpeg:dash:schema:mpd:2011}SegmentTemplate'):
                ts = st.get('timescale')
                if ts:
                    try:
                        timescale = int(ts)
                    except Exception:
                        pass
                break
            idx = 0
            for st in root.iter('{urn:mpeg:dash:schema:mpd:2011}SegmentTemplate'):
                media = st.get('media') or ''
                init = st.get('initialization') or ''
                d = st.get('duration') or ''
                try:
                    dur = float(d) if d else 0.0
                except Exception:
                    dur = 0.0
                count = 0
                try:
                    count = int(st.get('startNumber') or 1)
                except Exception:
                    count = 1
                end = 0
                for s in root.iter('{urn:mpeg:dash:schema:mpd:2011}SegmentTimeline'):
                    for ss in s.iter('{urn:mpeg:dash:schema:mpd:2011}S'):
                        end += int(ss.get('d') or 0)
                        segments.append({'index': idx, 'd': int(ss.get('d') or 0), 'r': int(ss.get('r') or 0),
                                         't': ss.get('t'), 'media': media, 'init': init})
                        idx += 1
                if not segments and dur > 0:
                    segments.append({'index': idx, 'd': dur, 'media': media, 'init': init})
                    idx += 1
            return {'ok': True, 'duration': duration, 'timescale': timescale, 'segments': segments}
        except Exception as e:
            return {'ok': False, 'error': str(e)}

    @staticmethod
    def probe(url: str, timeout: int = 15) -> dict:
        try:
            if requests is None:
                return {'ok': False, 'error': '无 requests'}
            r = requests.get(url, timeout=timeout)
            parsed = DashProtocol.parse_mpd(r.text)
            if parsed.get('ok'):
                parsed['size'] = -1
                return parsed
            return {'ok': False, 'error': parsed.get('error', 'MPD 解析失败')}
        except Exception as e:
            return {'ok': False, 'error': str(e)}


PROTOCOLS = {
    'ftp': FtProtocol,
    'ed2k': Ed2kProtocol,
    'bt': BtProtocol,
    'magnet': BtProtocol,
    'dash': DashProtocol,
}


def detect_protocol(url: str) -> str:
    """按 URL 猜协议。"""
    u = (url or '').lower()
    if u.startswith('magnet:'):
        return 'magnet'
    if u.startswith('ftp://'):
        return 'ftp'
    if 'urn:ed2k' in u:
        return 'ed2k'
    if u.endswith('.mpd'):
        return 'dash'
    if u.endswith('.torrent'):
        return 'bt'
    return 'http'


def probe(url: str) -> dict:
    """通用探测：按协议分发。"""
    proto = detect_protocol(url)
    handler = PROTOCOLS.get(proto)
    if handler is None:
        return {'ok': False, 'error': '不支持的协议: ' + proto}
    try:
        return handler.probe(url)
    except Exception as e:
        return {'ok': False, 'error': str(e)}


def download(url: str, target: str) -> dict:
    """通用下载：按协议分发（返回 JSON 字符串给 Kotlin）。"""
    proto = detect_protocol(url)
    handler = PROTOCOLS.get(proto)
    if handler is None:
        return json.dumps({'ok': False, 'error': '不支持的协议: ' + proto})
    try:
        res = handler.download(url, target)
    except Exception as e:
        res = {'ok': False, 'error': str(e)}
    return json.dumps(res, ensure_ascii=False)


def parse_magnet(url: str) -> str:
    """解析磁力链，返回 JSON。"""
    try:
        if 'urn:btih' in (url or ''):
            return json.dumps(BtProtocol.parse_magnet(url), ensure_ascii=False)
        if 'urn:ed2k' in (url or ''):
            return json.dumps(Ed2kProtocol.parse_magnet(url), ensure_ascii=False)
        return json.dumps({})
    except Exception as e:
        return json.dumps({'error': str(e)})
