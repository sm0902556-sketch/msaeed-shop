# بيعمل web.json: رقم نسخة + بصمة كل ملف، عشان البرنامج على الموبايل يحدّث نفسه من الموقع
import os, json, time, hashlib, sys
root = 'app/src/main/assets'
files = {}
for d, _, fs in os.walk(root):
    for f in fs:
        p = os.path.join(d, f); rel = os.path.relpath(p, root).replace(os.sep, '/')
        if rel == 'web.json': continue
        files[rel] = hashlib.sha1(open(p, 'rb').read()).hexdigest()
notes = open('app/web-notes.txt', encoding='utf-8').read().strip() if os.path.exists('app/web-notes.txt') else ''
json.dump({'v': int(time.time()), 'notes': notes, 'files': files}, open(os.path.join(root, 'web.json'), 'w', encoding='utf-8'), ensure_ascii=False)
print(len(files), 'files')
