"""Read-only verification of the complete Gecko release-source member inventory."""
from pathlib import Path, PurePosixPath
import hashlib,json
root=Path(__file__).resolve().parent
record=json.loads((root/'RIPPLE_SOURCE_INVENTORY.json').read_text(encoding='utf-8'))
assert record['schema']==1 and record['version']=='157.0.20261005135250'
seen=set()
for row in record['files']:
 name=row['path']; parts=PurePosixPath(name)
 assert isinstance(name,str) and not parts.is_absolute() and '\\' not in name
 assert all(x not in ('','.','..') for x in name.split('/')) and name not in seen
 seen.add(name); path=root/name
 assert path.is_file() and not path.is_symlink() and path.resolve().is_relative_to(root.resolve())
 assert not any(p.is_symlink() or (hasattr(p,'is_junction') and p.is_junction()) for p in path.parents if p.is_relative_to(root))
 h=hashlib.sha256(); size=0
 with path.open('rb') as stream:
  for block in iter(lambda:stream.read(1024*1024),b''):size+=len(block);h.update(block)
 assert size==row['bytes'] and h.hexdigest()==row['sha256'],name
members=list(root.rglob('*'))
assert not any(p.is_symlink() or (hasattr(p,'is_junction') and p.is_junction()) for p in members)
actual={p.relative_to(root).as_posix() for p in members if p.is_file()}
assert actual==seen|{'RIPPLE_SOURCE_INVENTORY.json'},'Member set differs'
assert len(seen)==record['totalFiles'] and sum(row['bytes'] for row in record['files'])==record['totalBytes']
print(json.dumps({'passed':True,'files':len(seen),'bytes':record['totalBytes'],'scope':'Source/notices byte verification only; no native rebuild or APK/runtime claim'}))
