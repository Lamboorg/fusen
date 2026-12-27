#!/usr/bin/env python3
"""
Packs every clip from the audio branch into the APK's assets.

    python3 tools/bundle_audio.py AUDIO_BRANCH_DIR OUT_DIR

AUDIO_BRANCH_DIR holds manifest.json, index.tsv and the pack zips (n5.zip ... s3.zip).
OUT_DIR gets:
  audio.bin      all .ogg files back to back (the APK stores it uncompressed, so the app
                 plays a slice of it straight from the APK with MediaPlayer)
  audio.idx      one line per clip: key <TAB> offset <TAB> length
                 key = <pack>/<file> for word and kanji clips, s/<id> for example sentences
  manifest.json  copied (pack names, voice credit)
  index.tsv      copied (word -> clips)
Fails if a pack is missing, so a release never ships without its audio.
"""
import json
import os
import shutil
import sys
import zipfile


def is_sentence_pack(pid):
    return len(pid) >= 2 and pid[0] == 's' and pid[1].isdigit()


def main(src, out):
    os.makedirs(out, exist_ok=True)
    with open(os.path.join(src, 'manifest.json'), encoding='utf-8') as f:
        man = json.load(f)
    packs = man.get('packs') or []
    if not packs:
        sys.exit('bundle: manifest has no packs')
    keys = set()
    off = 0
    words = sentences = 0
    with open(os.path.join(out, 'audio.bin'), 'wb') as blob, \
            open(os.path.join(out, 'audio.idx'), 'w', encoding='utf-8', newline='\n') as idx:
        for p in packs:
            pid = p['id']
            path = os.path.join(src, p['file'])
            if not os.path.exists(path):
                sys.exit(f'bundle: {p["file"]} is missing')
            sent = is_sentence_pack(pid)
            with zipfile.ZipFile(path) as z:
                for info in z.infolist():
                    name = os.path.basename(info.filename)
                    if info.is_dir() or not name.endswith('.ogg'):
                        continue
                    key = ('s/' if sent else pid + '/') + name[:-4]
                    if key in keys:
                        continue
                    data = z.read(info)
                    if not data:
                        continue
                    # the app packs offset and length into one long: length < 16 MB, offset < 512 GB
                    assert len(data) < (1 << 24) and off < (1 << 39), key
                    blob.write(data)
                    idx.write(f'{key}\t{off}\t{len(data)}\n')
                    keys.add(key)
                    off += len(data)
                    if sent:
                        sentences += 1
                    else:
                        words += 1
    shutil.copyfile(os.path.join(src, 'manifest.json'), os.path.join(out, 'manifest.json'))
    shutil.copyfile(os.path.join(src, 'index.tsv'), os.path.join(out, 'index.tsv'))

    # every clip the word index points at must be in the bundle
    missing = 0
    with open(os.path.join(src, 'index.tsv'), encoding='utf-8') as f:
        for line in f:
            c = line.rstrip('\n').split('\t')
            if len(c) >= 5 and c[2] and f'{c[3]}/{c[4]}' not in keys:
                missing += 1
    print(f'bundle: {words} word/kanji clips, {sentences} sentence clips, {off / 1e6:.1f} MB; '
          f'{missing} index entries without a clip')
    if words == 0 or sentences == 0:
        sys.exit('bundle: empty')


if __name__ == '__main__':
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    main(sys.argv[1], sys.argv[2])
