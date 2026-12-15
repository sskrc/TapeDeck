"""Fails if compiled classes reference platform APIs newer than the given API level.

usage: apicheck.py <classes dir> <api-versions.xml> <minSdk> [skip prefix]
Classes whose path starts with the skip prefix (e.g. jp/tapedeck/Compat) are not
checked: they guard newer calls with Build.VERSION.SDK_INT themselves.
Reads constant pools directly (no javap) and resolves members through the
superclass/interface chain recorded in api-versions.xml.
"""
import os
import struct
import sys
import xml.etree.ElementTree as ET


def lv(v):
    return float(v.split(':')[-1]) if v else 1.0


def load_api(path):
    classes = {}
    for c in ET.parse(path).getroot().iter('class'):
        name = c.get('name')
        since = lv(c.get('since', '1'))
        members = {}
        for m in c:
            if m.tag in ('method', 'field'):
                members[m.get('name')] = lv(m.get('since')) if m.get('since') else since
        supers = [e.get('name') for e in c if e.tag in ('extends', 'implements')]
        classes[name] = (since, members, supers)
    return classes


def read_pool(data):
    count = struct.unpack('>H', data[8:10])[0]
    pool = [None] * count
    i, p = 1, 10
    while i < count:
        tag = data[p]
        if tag == 1:
            ln = struct.unpack('>H', data[p + 1:p + 3])[0]
            pool[i] = ('utf8', data[p + 3:p + 3 + ln].decode('utf-8', 'replace'))
            p += 3 + ln
        elif tag in (3, 4):
            p += 5
        elif tag in (5, 6):
            p += 9; i += 1
        elif tag == 7:
            pool[i] = ('class', struct.unpack('>H', data[p + 1:p + 3])[0]); p += 3
        elif tag == 8:
            p += 3
        elif tag in (9, 10, 11):
            ci, nt = struct.unpack('>HH', data[p + 1:p + 5])
            pool[i] = ({9: 'field', 10: 'method', 11: 'method'}[tag], ci, nt); p += 5
        elif tag == 12:
            n, d = struct.unpack('>HH', data[p + 1:p + 5])
            pool[i] = ('nat', n, d); p += 5
        elif tag == 15:
            p += 4
        elif tag == 16:
            p += 3
        elif tag in (17, 18):
            p += 5
        elif tag in (19, 20):
            p += 3
        else:
            raise ValueError('bad tag %d' % tag)
        i += 1
    return pool


def resolve(api, owner, key, seen=None):
    """since-level of member key on owner or its supertypes; None if unknown."""
    seen = seen or set()
    if owner in seen or owner not in api:
        return None
    seen.add(owner)
    since, members, supers = api[owner]
    if key in members:
        return members[key]
    best = None
    for s in supers:
        v = resolve(api, s, key, seen)
        if v is not None and (best is None or v < best):
            best = v
    return best


def main():
    root, xml, level = sys.argv[1], sys.argv[2], int(sys.argv[3])
    skip = sys.argv[4] if len(sys.argv) > 4 else None
    api = load_api(xml)
    problems = set()
    for dp, _, files in os.walk(root):
        for f in files:
            if not f.endswith('.class'):
                continue
            data = open(os.path.join(dp, f), 'rb').read()
            pool = read_pool(data)
            utf = lambda k: pool[k][1]
            me = os.path.relpath(os.path.join(dp, f), root)
            if skip and me.replace(os.sep, '/').startswith(skip):
                continue
            for e in pool:
                if not e:
                    continue
                if e[0] == 'class':
                    n = utf(e[1])
                    if n.startswith('['):
                        continue
                    if n in api and api[n][0] > level:
                        problems.add('%s: class %s (API %g)' % (me, n, api[n][0]))
                elif e[0] in ('method', 'field'):
                    owner = utf(pool[e[1]][1])
                    if owner.startswith('[') or owner not in api:
                        continue
                    nat = pool[e[2]]
                    name, desc = utf(nat[1]), utf(nat[2])
                    key = name + desc if e[0] == 'method' else name
                    v = resolve(api, owner, key)
                    if v is not None and v > level:
                        problems.add('%s: %s.%s (API %g)' % (me, owner, key, v))
    for p in sorted(problems):
        print('  NEWER THAN API %d: %s' % (level, p))
    print('  api check: %d problem(s)' % len(problems))
    sys.exit(1 if problems else 0)


main()
