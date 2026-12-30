#!/usr/bin/env python3
"""Checks a running engine:  ENGINE_KEY=… test/engine_test.py [port]   (display files of the BTF repository)"""
import json, os, socket, sys, uuid, threading, time, urllib.request, urllib.error, xml.etree.ElementTree as ET
PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 8790
KEY = os.environ['ENGINE_KEY']; bad = []

def call(path, body, user='anna', key=KEY, timeout=30):
    r = urllib.request.Request(f'http://127.0.0.1:{PORT}{path}', json.dumps(body).encode() if body is not None else None, {'X-Engine-Key': key, 'X-Engine-User': user, 'Content-Type': 'application/json'})
    try: return urllib.request.urlopen(r, timeout=timeout)
    except urllib.error.HTTPError as e: return e

class Display:
    def __init__(self, file=None, macros=None, user='anna', key=None):
        self.user = user; self.msgs = []; self.xml = None; self.pv = {}; self.open = []; self.asks = []; self.toasts = []
        self.tag = str(uuid.uuid4())
        self.r = call('/session', {'tag': self.tag, **({'key': key} if key else {'file': file, 'macros': macros or {}})}, user, timeout=60)
        self.status = self.r.status
        if self.status != 200: self.error = json.loads(self.r.read())['error']; return
        self.id = json.loads(self.r.readline())['id']; threading.Thread(target=self.run, daemon=True).start()
    def run(self):
        try:
            for l in self.r:
                m = json.loads(l); self.msgs.append(m['t'])
                if m['t'] == 'display': self.xml = ET.fromstring(m['xml'])
                elif m['t'] == 'widgets':
                    for x in m['list']:
                        new = ET.fromstring(x['xml']); old = next((w for w in self.xml.iter('widget') if w.get('id') == str(x['id'])), None)
                        if old is not None:
                            for c in list(old):
                                if c.tag not in ('widget', 'tabs'): old.remove(c)
                            for i, c in enumerate(new): old.insert(i, c)
                elif m['t'] == 'pv': self.pv[m['name']] = m['v']
                elif m['t'] == 'ask': self.asks.append(m)
                elif m['t'] == 'open': self.open.append(m)
                elif m['t'] in ('toast', 'problem'): self.toasts.append(m['text'])
        except Exception: pass
    def find(self, name): return next(w for w in self.xml.iter('widget') if w.findtext('name') == name)
    def text(self, name): return self.find(name).findtext('text')
    def act(self, name, do, **more): return call('/act', {'session': self.id, 'do': do, 'widget': int(self.find(name).get('id')), **more}, self.user).status
    def answer(self, value):
        self.until(lambda: self.asks); q = self.asks.pop(0); call('/act', {'session': self.id, 'do': 'answer', 'id': q['id'], 'value': value}, self.user); return q
    def until(self, f, s=20):
        end = time.time() + s
        while time.time() < end:
            try:
                if f(): return True
            except (StopIteration, AttributeError, TypeError, KeyError): pass
            time.sleep(.1)
        return False
    def close(self): call('/act', {'do': 'close', 'tag': self.tag}, self.user)

def check(what, ok, more=''):
    print(('ok    ' if ok else 'WRONG ') + what, more if not ok else ''); ok or bad.append(what)

t = time.time(); p = Display('opi/accumulator/pretune/pretune.bob')
check('pretune opens', p.until(lambda: '87' in p.text('lbl_nris')), p.xml is not None and p.text('lbl_nris')); print('      after %.1f s' % (time.time() - t))
check('its tables have rows', p.until(lambda: len(json.loads(p.find('tbl_risultati').findtext('live_rows'))) == 12))
p.act('pt_cerca', 'write', value='QUA*'); check('typing runs the script', p.until(lambda: 'of 27' in p.text('lbl_nris')), p.text('lbl_nris'))
check('local PVs arrive', p.until(lambda: any(v.get('text') == 'QUA*' for v in p.pv.values())), list(p.pv.items())[:5])
p.act('tbl_risultati', 'select', rows=[0, 1], column=0); time.sleep(1); p.act('cmd_aggiungi_sel', 'click')
if p.until(lambda: p.asks, 3): p.answer('true')
check('selected table rows are used', p.until(lambda: p.text('lbl_nel').startswith('2 ')), p.text('lbl_nel'))
p.act('cmd_nuovo', 'click'); q = p.answer(None); check('Cancel is a no', q['kind'] == 'confirm' and time.sleep(1) is None and p.text('lbl_nel').startswith('2 '), q)
m = Display('opi/epik8s-opi/unimag-opi/mag_btf.bob', {'ZONE': 'TM', 'FACILITY': 'BTF', 'GROUP': 'mag', 'CONFFILE': '../../../deploy/values.yaml'})
rows = lambda d: [w for w in d.xml.iter('widget') if (w.findtext('name') or '').startswith('Instance_mag')]
check('magnet list has 10 rows', m.until(lambda: len(rows(m)) == 10), m.xml is not None and len(rows(m)))
def ctrl(d): return next(w for w in rows(d)[1].iter('widget') if w.findtext('name') == 'CustomControl')
m.until(lambda: ctrl(m) is not None); call('/act', {'session': m.id, 'do': 'click', 'widget': int(ctrl(m).get('id'))}, 'anna')
check('a button opens a display', m.until(lambda: m.open), m.toasts)
if m.open:
    d = Display(key=m.open[0]['key']); check('by its key, with macros a link may not carry', d.status == 200 and d.until(lambda: d.xml is not None), m.open[0]); print('      ', m.open[0]['file'], list(m.open[0]['macros'])[:6]); d.close()
    check('another user cannot use that key', Display(key=m.open[0]['key'], user='bruno').status != 200)
held = lambda: sum(u['pvs'] for u in json.loads(call('/status', None).read())['users']); before = held()
l = Display('opi/Launcher_btf.bob', user='dora'); inside = lambda: [sum(1 for _ in t.iter('widget')) for t in next(w for w in l.xml.iter('widget') if w.get('type') == 'tabs').find('tabs')]
check('tabs have their contents', l.until(lambda: sum(inside()) > 20), l.xml is not None and inside()); time.sleep(4)
during = held(); l.close(); check('closing it closes its PVs', during > before + 100 and l.until(lambda: held() <= before + 5), (before, during, held()))
b = Display('opi/accumulator/pretune/pretune.bob', user='bruno'); b.until(lambda: '87' in b.text('lbl_nris')); check('another user starts afresh', b.text('lbl_nris').endswith('87'), b.text('lbl_nris'))
b.id, own = p.id, b.id; check("another user's display is out of reach", b.act('pt_cerca', 'write', value='X') == 404); b.id = own
print('      ', call('/status', None).read().decode()); b.close(); m.close()

check('no key, no entry', call('/session', {'file': 'opi/Launcher.bob'}, key='x' * 20).status == 401)
for what, f, mac in [('outside the displays', '../../../etc/passwd', {}), ('other file', 'deploy/values.yaml', {}), ('absolute', '/etc/x.bob', {}), ('web address', 'http://example.org/x.bob', {})]: check('refused: ' + what, Display(f, mac).status == 400)
for v in ['http://example.org/x.bob', 'file:/tmp/x.bob', '__import__("os")', "a'b", 'a\nb', '1: exec pvStr0 #', 'a;b', '`x`', 'jar:file:/x', 'x//y', 'examples:/x.bob']: check('refused macro: ' + repr(v), Display('opi/Launcher.bob', {'X': v}).status == 400)
for v in ['BTF:MAG:EASY', '../../deploy/values.yaml', 'loc://x', 'TM,TL', 'a b', '', '100%', 'è']: e = Display('opi/sensors/magnetProbes_v2.bob', {'X': v}); check('accepted macro: ' + repr(v), e.status == 200, getattr(e, 'error', '')); e.status == 200 and e.close()
check('malformed request', call('/act', {'do': 'click'}).status in (400, 404) and call('/act', {'session': p.id, 'do': 'click', 'widget': 'x'}).status == 400)
count = lambda: sum(u['displays'] for u in json.loads(call('/status', None).read())['users'])
time.sleep(3); check('closed displays are gone', count() == 1, count())
body = json.dumps({'file': 'opi/sensors/magnetProbes_v2.bob'}).encode(); c = socket.create_connection(('127.0.0.1', PORT))
c.sendall(f'POST /session HTTP/1.1\r\nHost: x\r\nX-Engine-Key: {KEY}\r\nX-Engine-User: carla\r\nContent-Length: {len(body)}\r\n\r\n'.encode() + body); time.sleep(6); before = count(); c.close(); t = time.time()
while count() > before - 1 and time.time() - t < 90: time.sleep(1)
check('so are those whose connection dropped', before == 2 and count() == 1, (before, count())); print('      after %.0f s' % (time.time() - t))
print(len(bad), 'wrong', bad); sys.exit(bool(bad))
