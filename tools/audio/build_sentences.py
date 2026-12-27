#!/usr/bin/env python3
"""Audio for the example sentences (Tanaka corpus) in the app's dictionary, made with VOICEVOX.

Readings are checked. VOICEVOX's reading (OpenJTalk, the kana of its /audio_query) is kept when it agrees with
UniDic (MeCab via fugashi) or Sudachi. When it agrees with neither, the Tanaka corpus' own word index decides
(tanaka_index.tsv.gz: the words of each sentence with their readings, checked by hand; readings that aren't given
come from JMdict). If UniDic and Sudachi agree and fit the index, VOICEVOX is the odd one out: the kanji words are
spelled out in kana as UniDic reads them, synthesised again and checked again. Otherwise VOICEVOX is kept if every
word's reading is in what it says, or UniDic's reading is used if that fits.
Anything else gets no clip, so the app never plays a reading that might be wrong. Sentences with numbers or Latin
letters are left to VOICEVOX.

The app finds a clip by its id, sha1(ID_SALT + TAB + sentence)[:14] (data/Voice.kt sentenceId()), at
s/<first 2 chars of id>/<id>.ogg on the audio branch (fetched one at a time when tapped), and in the s1, s2, ...
zip packs (for downloading all of them).

usage:
  build_sentences.py --app <repo> --engine http://127.0.0.1:50021 --render <dir> --shard i/N [--prev <old audio branch>]
  build_sentences.py --app <repo> --merge <dir,dir,...> --out <out dir with the word packs' manifest.json>
"""
import argparse
import gzip
import hashlib
import json
import os
import re
import shutil
import sqlite3
import sys
import tempfile
import threading
import time
import zipfile
from concurrent.futures import ThreadPoolExecutor

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from build_audio import Voicevox, hira, kata, pron, transcode  # noqa: E402

# Clip ids are sha1(ID_SALT + TAB + sentence): they never change, so the app's links stay valid.
# CONTENT_VERSION goes in the manifest; when it changes, the app drops the clips it has cached.
ID_SALT = 'S2'
CONTENT_VERSION = 'S3'
PART_BYTES = 90 * 1024 * 1024   # GitHub serves files up to 100 MB

JP = re.compile(r'[\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff々〆ヶ]')
KANJI = re.compile(r'[\u3400-\u4dbf\u4e00-\u9fff々〆ヶ]')
NUM_LATIN = re.compile(r'[0-9０-９A-Za-zＡ-Ｚａ-ｚ]')


def sid(ja):
    return hashlib.sha1(f'{ID_SALT}\t{ja}'.encode()).hexdigest()[:14]


_tagger = None
_sudachi = None
# MeCab and Sudachi tokenizers can't be used from two threads at once
_reader_lock = threading.Lock()


def tagger():
    """MeCab with full UniDic when installed (CI), else unidic-lite."""
    global _tagger
    if _tagger is None:
        from fugashi import Tagger
        try:
            import unidic
            if not os.path.exists(os.path.join(unidic.DICDIR, 'sys.dic')):
                raise RuntimeError('full UniDic not downloaded')
            _tagger = Tagger('-d "' + unidic.DICDIR + '"')
            print('reader: UniDic (full)', flush=True)
        except Exception as e:
            import unidic_lite
            _tagger = Tagger('-d "' + unidic_lite.DICDIR + '"')
            print('reader: unidic-lite', e, flush=True)
    return _tagger


def sudachi():
    """Sudachi (full dictionary) as a second, independent opinion; None if it isn't installed."""
    global _sudachi
    if _sudachi is None:
        try:
            from sudachipy import Dictionary, SplitMode
            t = Dictionary(dict='full').create(mode=SplitMode.C)
            _sudachi = (t,)
        except Exception as e:
            print('sudachi not available:', e, flush=True)
            _sudachi = (None,)
    return _sudachi[0]


def spron(s):
    """Pronunciation key (the same one the word packs use): spellings that sound the same compare equal."""
    return pron(s)


def feat(w, name):
    v = getattr(w.feature, name, None)
    return None if v in (None, '*', '') else v


def unidic(text):
    """[(surface, kana, pron)] from UniDic, or None when it can't read some word."""
    out = []
    with _reader_lock:
        words = [(w.surface, feat(w, 'kana'), feat(w, 'pron')) for w in tagger()(text)]
    for surf, kana, pr in words:
        if not JP.search(surf):
            out.append((surf, '', ''))   # punctuation
            continue
        if not kana or not pr:
            if KANJI.search(surf):
                return None
            kana = pr = kata(surf)
        out.append((surf, kana, pr))
    return out


PARTICLE_SOUND = {'は': 'ワ', 'へ': 'エ', 'を': 'オ'}


def sudachi_reading(text):
    """Sudachi's pronunciation of the sentence, or None."""
    t = sudachi()
    if t is None:
        return None
    out = []
    with _reader_lock:
        morphs = [(m.surface(), m.reading_form(), m.part_of_speech()[0]) for m in t.tokenize(text)]
    for surf, r, pos in morphs:
        if not JP.search(surf):
            continue
        if not r or (KANJI.search(surf) and not JP.search(r)):
            return None
        if pos == '助詞' and surf in PARTICLE_SOUND:
            r = PARTICLE_SOUND[surf]
        out.append(r)
    return spron(''.join(out))


def variants(toks):
    """The sentence with its kanji words spelled out: in katakana, then in hiragana."""
    k = ''.join(kana if KANJI.search(surf) else surf for surf, kana, _ in toks)
    h = ''.join(hira(kana) if KANJI.search(surf) else surf for surf, kana, _ in toks)
    return [k, h]


BTOK = re.compile(r'^(?P<head>[^()\[\]{}~]+)(?:\((?P<read>[^)]+)\))?(?:\[\d+\])?(?:\{(?P<surf>[^}]+)\})?~?$')


def load_index():
    path = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'tanaka_index.tsv.gz')
    out = {}
    with gzip.open(path, 'rt', encoding='utf-8') as f:
        for line in f:
            ja, _, b = line.rstrip('\n').partition('\t')
            out[ja] = b
    return out


class Index:
    """Expected word readings of a sentence, from the Tanaka index (B line) and JMdict."""

    def __init__(self, dbpath):
        self.lines = load_index()
        self.db = sqlite3.connect(dbpath, check_same_thread=False)
        self.cache = {}

    def jmdict(self, head):
        if head not in self.cache:
            kana = []
            for (k,) in self.db.execute('select e.kana from form f join entry e on e.id = f.id where f.text = ?', (head,)):
                kana += [x for x in k.split('|') if x and x not in kana]
            self.cache[head] = kana
        return self.cache[head]

    def expected(self, ja):
        """One list of acceptable readings per checkable word (words with kanji)."""
        out = []
        for tok in self.lines.get(ja, '').split(' '):
            m = BTOK.match(tok)
            if not m or not KANJI.search(m.group('head')):
                continue
            head, read, surf = m.group('head'), m.group('read'), m.group('surf')
            cands = [read] if read else self.jmdict(head)
            if not cands:
                continue
            surface = surf or head
            if surface.startswith(head):
                exp = cands   # 私(わたし){私の}: the reading is there as it is
            else:
                # a spelling variant: the surface's kana must fit the reading (種を蒔く{種をまく})
                pat = '^' + re.sub(r'(\.\+\?)+', '.+?', ''.join('.+?' if KANJI.search(ch) else re.escape(kata(ch)) for ch in surface)) + '$'
                exp = [c for c in cands if re.match(pat, kata(c))]
                if not exp:
                    # inflected: the reading without the okurigana that changed (受ける{受けた} -> うけ)
                    p = 0
                    while p < min(len(head), len(surface)) and head[p] == surface[p]:
                        p += 1
                    tail = head[p:]
                    if p > 0 and tail and not KANJI.search(tail):
                        exp = [c[:-len(tail)] for c in cands if hira(c).endswith(hira(tail)) and len(c) > len(tail)]
            if exp:
                out.append(exp)
        return out

    @staticmethod
    def keys(c):
        """pron() of a word on its own, plus how its first sound can come out after the word before it
        (pron lengthens オ+ウ to オオ and エ+イ to エエ: を受けた -> オオケタ)."""
        k = pron(c)
        out = {k} if k else set()
        if k[:1] == 'ウ':
            out.add('オ' + k[1:])
        elif k[:1] == 'イ':
            out.add('エ' + k[1:])
        return out

    @classmethod
    def fits(cls, reading, expected):
        return all(any(k in reading for c in cands for k in cls.keys(c)) for cands in expected)


class Sentences(Voicevox):
    index = None

    def query(self, text):
        q = super().query(text)
        q['speedScale'] = 0.95
        q['prePhonemeLength'] = 0.1
        q['postPhonemeLength'] = 0.15
        return q

    def decide(self, ja):
        """
        Returns (how, query, detail). how: 'text' (VOICEVOX's reading agrees with UniDic or Sudachi), 'tanaka'
        (it fits the corpus index), 'unchecked' (numbers / Latin letters): all three read the sentence as written;
        'kana' (the kanji spelled out as UniDic reads them); None: no clip, the reading can't be guaranteed.
        """
        q = self.query(ja)
        if NUM_LATIN.search(ja):
            return 'unchecked', q, ''
        toks = unidic(ja)
        ud = spron(''.join(p for _, _, p in toks)) if toks is not None else None
        sd = sudachi_reading(ja)
        vv = spron(q.get('kana', ''))
        if vv and (vv == ud or vv == sd):
            return 'text', q, ''
        detail = f'voicevox {vv} / unidic {ud} / sudachi {sd}'
        exp = self.index.expected(ja) if self.index else []
        if not exp:
            return None, None, detail + ' / no index'
        vv_fits = bool(vv) and Index.fits(vv, exp)
        ud_fits = toks is not None and bool(ud) and Index.fits(ud, exp)

        def spelled():
            for t in variants(toks):
                k = self.query(t)
                if spron(k.get('kana', '')) == ud:
                    return k
            return None

        if ud_fits and ud == sd:
            k = spelled()
            if k is not None:
                return 'kana', k, detail
        if vv_fits:
            return 'tanaka', q, detail
        if ud_fits:
            k = spelled()
            if k is not None:
                return 'kana', k, detail
        return None, None, detail + ' / index ' + ' '.join('|'.join(c) for c in exp)


def unpack_db(app):
    work = tempfile.mkdtemp(prefix='fusen-s-')
    dbpath = os.path.join(work, 'dict.db')
    with gzip.open(os.path.join(app, 'app/src/main/assets/dict.db.gz')) as src, open(dbpath, 'wb') as dst:
        shutil.copyfileobj(src, dst)
    return dbpath


def load_sentences(app, dbpath=None):
    path = dbpath or unpack_db(app)
    db = sqlite3.connect(path)
    rows = [r[0] for r in db.execute('select ja from example order by id')]
    db.close()
    if dbpath is None:
        shutil.rmtree(os.path.dirname(path), ignore_errors=True)
    return rows


def render(a):
    dbpath = unpack_db(a.app)
    sents = load_sentences(a.app, dbpath)
    si, sn = (int(x) for x in a.shard.split('/'))
    mine = [(sid(ja), ja) for ja in sents if int(sid(ja), 16) % sn == si]
    if a.limit:
        mine = mine[:a.limit]
    os.makedirs(a.render, exist_ok=True)
    print(f'shard {si}/{sn}: {len(mine)} of {len(sents)} sentences', flush=True)
    todo = list(mine)
    reused = 0
    vv = Sentences(a.engine)
    vv.index = Index(dbpath)
    tmp = tempfile.mkdtemp(prefix='fusen-wav-')
    stats = {'text': 0, 'tanaka': 0, 'kana': 0, 'unchecked': 0, 'skipped': 0, 'error': 0, 'reused': 0}
    hows = []
    notes = []
    t0 = time.time()

    def one(job):
        i, ja = job
        wav = os.path.join(tmp, i + '.wav')
        dst = os.path.join(a.render, i + '.ogg')
        try:
            how, q, detail = vv.decide(ja)
            if how is None:
                return i, ja, 'skipped', detail
            # the published clip was made from the sentence as written with the same settings: same audio
            old = os.path.join(a.prev, 's', i[:2], i + '.ogg') if a.prev else ''
            if how != 'kana' and old and os.path.exists(old):
                shutil.copy(old, dst)
                return i, ja, how + '+', detail
            vv.synth(q, wav)
        except Exception as e:
            return i, ja, 'error', str(e)
        ok = transcode(wav, dst, bitrate='16k', application='voip')
        if os.path.exists(wav):
            os.remove(wav)
        return i, ja, how if ok else 'error', detail

    done = 0
    with ThreadPoolExecutor(2) as ex:
        for i, ja, how, detail in ex.map(one, todo):
            if how.endswith('+'):
                how = how[:-1]
                stats['reused'] += 1
            stats[how] += 1
            hows.append(f'{i}\t{how}')
            if how in ('tanaka', 'kana', 'skipped', 'error') and len(notes) < 600:
                notes.append(f'{how}\t{ja}\t{detail}')
            done += 1
            if done % 100 == 0:
                print(f'  {done}/{len(todo)} ({time.time() - t0:.0f}s) {stats}', flush=True)
    print('stats', json.dumps(stats), flush=True)
    for n in notes[:250]:
        print('  ' + n, flush=True)
    with open(os.path.join(a.render, f'how-{si}.tsv'), 'w', encoding='utf-8') as f:
        f.write('\n'.join(hows) + '\n')
    with open(os.path.join(a.render, f'stats-{si}.json'), 'w', encoding='utf-8') as f:
        json.dump({'stats': stats, 'reused': reused, 'notes': notes}, f, ensure_ascii=False, indent=1)
    shutil.rmtree(tmp, ignore_errors=True)


def merge(a):
    sents = load_sentences(a.app)
    ids = [sid(ja) for ja in sents]
    files = {}
    for d in [d for d in a.merge.split(',') if d]:
        for fn in os.listdir(d):
            if fn.endswith('.ogg'):
                files.setdefault(fn[:-4], os.path.join(d, fn))
    have = [i for i in ids if i in files]
    print(f'sentences with a clip: {len(have)}/{len(ids)}', flush=True)
    # one file per sentence, fetched when tapped
    for i in have:
        dst = os.path.join(a.out, 's', i[:2])
        os.makedirs(dst, exist_ok=True)
        shutil.copy(files[i], os.path.join(dst, i + '.ogg'))
    # and the same in zip packs, to download everything for offline
    parts, cur, size = [], [], 0
    for i in have:
        n = os.path.getsize(files[i])
        if cur and size + n > PART_BYTES:
            parts.append(cur)
            cur, size = [], 0
        cur.append(i)
        size += n
    if cur:
        parts.append(cur)
    mpath = os.path.join(a.out, 'manifest.json')
    manifest = json.load(open(mpath, encoding='utf-8')) if os.path.exists(mpath) else {'version': int(time.time()), 'packs': []}
    manifest['packs'] = [p for p in manifest.get('packs', []) if not re.match(r's\d', p['id'])]
    for k, part in enumerate(parts, 1):
        pid = f's{k}'
        zpath = os.path.join(a.out, f'{pid}.zip')
        with zipfile.ZipFile(zpath, 'w', zipfile.ZIP_STORED) as z:
            for i in part:
                z.write(files[i], i + '.ogg')
        name = '例文の音声' + (f' {k}/{len(parts)}' if len(parts) > 1 else '')
        manifest['packs'].append({'id': pid, 'name': name, 'file': f'{pid}.zip', 'bytes': os.path.getsize(zpath),
                                  'files': len(part), 'words': len(part)})
        print(f'pack {pid}: {len(part)} sentences, {os.path.getsize(zpath) / 1e6:.1f} MB', flush=True)
    manifest['sentences'] = {'version': CONTENT_VERSION, 'count': len(have)}
    # how each clip was made (text / tanaka / kana / unchecked), for the next rebuild
    with open(os.path.join(a.out, 's', 'how.tsv'), 'w', encoding='utf-8') as f:
        for d in [d for d in a.merge.split(',') if d]:
            for fn in sorted(os.listdir(d)):
                if fn.startswith('how-') and fn.endswith('.tsv'):
                    f.write(open(os.path.join(d, fn), encoding='utf-8').read())
    with open(mpath, 'w', encoding='utf-8') as f:
        json.dump(manifest, f, ensure_ascii=False, indent=1)
    total = {}
    for d in [d for d in a.merge.split(',') if d]:
        for fn in os.listdir(d):
            if fn.startswith('stats-') and fn.endswith('.json'):
                for k, v in json.load(open(os.path.join(d, fn), encoding='utf-8'))['stats'].items():
                    total[k] = total.get(k, 0) + v
    print('rendered this run:', json.dumps(total), flush=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--app', required=True)
    ap.add_argument('--engine')
    ap.add_argument('--render')
    ap.add_argument('--shard', default='0/1')
    ap.add_argument('--prev', help='checkout of the published audio branch: reuse its clips')
    ap.add_argument('--merge')
    ap.add_argument('--out')
    ap.add_argument('--limit', type=int, default=0)
    a = ap.parse_args()
    if a.render:
        render(a)
    elif a.merge and a.out:
        merge(a)
    else:
        ap.error('--render or --merge/--out')


if __name__ == '__main__':
    main()
