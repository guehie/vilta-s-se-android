"""Personal arm64 rebuild of the 2.4.5 Play archive. Use in an empty build directory."""
from pathlib import Path
from zipfile import ZipFile, ZIP_STORED
import struct

old, new = 'com.freevisiontech.fvmobile', 'app.viltacam.localcamera245'

def swap(data, before, after):
    a, b = (s.encode('utf-16le') + b'\0\0' for s in (before, after))
    if len(a) != len(b) or data.count(a) != 1:
        raise ValueError(before)
    return data.replace(a, b)

def manifest(data):
    # Preserve fully qualified class names, isolate the app ID and both providers.
    for suffix in ['', '.fileProvider', '.provider']:
        data = swap(data, old + suffix, new + suffix)
    # Drop entire permission elements by their string-pool values, leaving indices intact.
    count, _, flags, start = struct.unpack_from('<IIII', data, 16)
    if flags & 0x100:
        raise ValueError('Expected UTF-16 binary XML')
    def string(index):
        if index >= count:
            raise ValueError(index)
        pos = 8 + start + struct.unpack_from('<I', data, 36 + index*4)[0]
        size = struct.unpack_from('<H', data, pos)[0]
        return data[pos+2:pos+2+size*2].decode('utf-16le')
    remove = {'android.permission.' + n for n in ['INTERNET', 'REQUEST_INSTALL_PACKAGES', 'READ_PHONE_STATE', 'GET_TASKS']}
    out = bytearray(data[:8])
    pos = 8
    while pos < len(data):
        kind, _, size = struct.unpack_from('<HHI', data, pos)
        if size < 8 or pos+size > len(data):
            raise ValueError('Broken AXML')
        if kind == 0x102 and string(struct.unpack_from('<I',data,pos+20)[0]) == 'uses-permission':
            name = string(struct.unpack_from('<I',data,pos+52)[0])
            if name in remove:
                if struct.unpack_from('<HHI',data,pos+size) != (0x103,16,24):
                    raise ValueError('Expected empty permission element')
                remove.remove(name)
                pos += size+24
                continue
        out.extend(data[pos:pos+size])
        pos += size
    if remove:
        raise ValueError(remove)
    struct.pack_into('<I', out, 4, len(out))
    return out

with ZipFile('original.apk') as base, ZipFile('main.obb') as expansion, ZipFile('bundle.apk','w') as out:
    if len(expansion.namelist()) != 72 or 'assets/help_zh300.pdf' not in expansion.namelist():
        raise ValueError('Incomplete 245 expansion')
    for item in base.infolist():
        name = item.filename
        if name.startswith('META-INF/') or (name.startswith('lib/') and not name.startswith('lib/arm64-v8a/')):
            continue
        b = base.read(item)
        if name == 'classes33.dex':
            b = Path('local.dex').read_bytes()
        if name == 'classes30.dex':
            b = Path('offline.dex').read_bytes()
        if name == 'AndroidManifest.xml':
            b = manifest(b)
        if name == 'resources.arsc':
            b = swap(b,old,new).replace(b'\x07\x07FVShare\x00',b'\x07\x07FVLocal\x00')
        out.writestr(name,b, item.compress_type)
    for item in expansion.infolist():
        name = item.filename
        if not name.startswith('assets/') or '/' in name[7:]:
            raise ValueError(name)
        # Match FVShare's base-first resource lookup. Never import an older firmware image.
        if name not in base.namelist() and not name.endswith('.bin'):
            out.writestr(name,expansion.read(item),ZIP_STORED)
