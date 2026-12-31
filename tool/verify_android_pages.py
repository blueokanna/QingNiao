"""Validate native ELF segments, RELRO and APK storage alignment without dependencies."""
import argparse
import json
import struct
import zipfile
from pathlib import Path

PAGE = 16384
MACHINES = {'armeabi-v7a': 40, 'arm64-v8a': 183, 'x86_64': 62}


def verify(apk, abi=None):
    records = []
    with zipfile.ZipFile(apk) as archive, open(apk, 'rb') as raw:
        for entry in archive.infolist():
            if not entry.filename.startswith('lib/') or not entry.filename.endswith('.so'):
                continue
            arch = entry.filename.split('/')[1]
            if abi and arch != abi:
                raise ValueError(f'Expected only {abi}, found {arch}')
            if abi is None and arch not in ('arm64-v8a', 'x86_64'):
                continue
            data = archive.read(entry)
            arm32 = arch == 'armeabi-v7a'
            ident = b'\x7fELF\x01\x01' if arm32 else b'\x7fELF\x02\x01'
            if data[:6] != ident or struct.unpack_from('<H', data, 18)[0] != MACHINES[arch]:
                raise ValueError(f'Unsupported ELF: {entry.filename}')
            if arm32:
                # ELF32 stores p_flags after p_memsz. Normalize to the ELF64 field order below.
                offset = struct.unpack_from('<I', data, 28)[0]
                size, count = struct.unpack_from('<HH', data, 42)
                headers = []
                for i in range(count):
                    h = struct.unpack_from('<8I', data, offset + i * size)
                    headers.append((h[0], h[6], *h[1:6], h[7]))
            else:
                offset = struct.unpack_from('<Q', data, 32)[0]
                size, count = struct.unpack_from('<HH', data, 54)
                headers = [struct.unpack_from('<IIQQQQQQ', data, offset + i * size) for i in range(count)]
            page = 4096 if arm32 else PAGE
            loads = [h for h in headers if h[0] == 1]
            problems = []
            if not loads or any(h[7] < page or (h[3] - h[2]) % page for h in loads):
                problems.append('ELF LOAD alignment')
            for h in (h for h in headers if h[0] == 0x6474e552):
                end = h[3] + h[6]
                if end % page and any(l[1] & 2 and l[3] <= h[3] and end < l[3] + l[6] for l in loads):
                    problems.append('RELRO shares trailing page with writable data')
            raw.seek(entry.header_offset + 26)
            name_length, extra_length = struct.unpack('<HH', raw.read(4))
            payload = entry.header_offset + 30 + name_length + extra_length
            if entry.compress_type != zipfile.ZIP_STORED or payload % PAGE:
                problems.append('APK native library is compressed or not 16 KB aligned')
            records.append({'library': entry.filename, 'loadAlignment': [h[7] for h in loads], 'errors': problems})
    if not records:
        raise ValueError(f'No {abi or "64-bit"} native libraries found')
    return records


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('apk', type=Path)
    parser.add_argument('--report', type=Path)
    parser.add_argument('--abi', choices=MACHINES, help='Require this single ABI, including the ELF machine type')
    args = parser.parse_args()
    result = verify(args.apk, args.abi)
    output = json.dumps(result, indent=2)
    print(output)
    if args.report:
        args.report.write_text(output + '\n', encoding='utf-8')
    raise SystemExit(1 if any(r['errors'] for r in result) else 0)
