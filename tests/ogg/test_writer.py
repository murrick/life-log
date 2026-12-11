#!/usr/bin/env python3
"""Offline integration test: synthetic Opus silence, Ogg inspection, FFmpeg decode."""
import pathlib
import struct
import subprocess
import tempfile

root = pathlib.Path(__file__).resolve().parents[2]
with tempfile.TemporaryDirectory() as tmp:
    tmp = pathlib.Path(tmp)
    sources = list((root / 'tests/ogg/stubs').rglob('*.java'))
    sources += [root / 'SaidIt/src/main/java/com/goodecho/app/OpusFileWriter.java',
                root / 'SaidIt/src/main/java/com/goodecho/app/OpusRingBuffer.java',
                root / 'SaidIt/src/main/java/com/goodecho/app/CaptureTimeline.java']
    subprocess.run(['javac', '-d', str(tmp), *map(str, sources)], check=True)
    ogg = tmp / 'silence.opus'
    subprocess.run(['java', '-cp', str(tmp), 'com.goodecho.app.Fixture', str(ogg)], check=True)
    data = ogg.read_bytes()
    pages = []
    pos = 0
    while pos < len(data):
        assert data[pos:pos+4] == b'OggS'
        count = data[pos+26]
        laces = data[pos+27:pos+27+count]
        end = pos + 27 + count + sum(laces)
        page = bytearray(data[pos:end])
        assert len(page) == end - pos and laces[-1] < 255
        stored = struct.unpack_from('<I', page, 22)[0]
        page[22:26] = b'\0' * 4
        crc = 0
        for byte in page:
            crc ^= byte << 24
            for _ in range(8):
                crc = ((crc << 1) ^ (0x04c11db7 if crc & 0x80000000 else 0)) & 0xffffffff
        assert crc == stored, 'invalid Ogg checksum'
        pages.append((page[5], struct.unpack_from('<Q', page, 6)[0],
                      struct.unpack_from('<I', page, 18)[0], bytes(page[27+count:])))
        pos = end
    assert len(pages) == 52
    assert [p[2] for p in pages] == list(range(52))
    assert [p[0] for p in pages] == [2] + [0] * 50 + [4]
    assert pages[0][3].startswith(b'OpusHead') and pages[1][3].startswith(b'OpusTags')
    assert [p[1] for p in pages[2:]] == [960 * i for i in range(1, 51)]
    pcm = tmp / 'decoded.pcm'
    subprocess.run(['ffmpeg', '-v', 'error', '-xerror', '-i', str(ogg), '-f', 's16le',
                    '-acodec', 'pcm_s16le', str(pcm)], check=True)
    assert pcm.stat().st_size == 48000 * 2, pcm.stat().st_size
    subprocess.run(['java', '-cp', str(tmp), 'com.goodecho.app.Fixture', str(ogg), 'lacing'], check=True)
    lacing = ogg.read_bytes()
    final_page = lacing.rfind(b'OggS')
    assert lacing[final_page + 26:final_page + 29] == bytes([2, 255, 0])
    subprocess.run(['java', '-cp', str(tmp), 'com.goodecho.app.Fixture', str(ogg), 'partial'], check=True)
    partial = ogg.read_bytes()
    final_page = partial.rfind(b'OggS')
    assert struct.unpack_from('<Q', partial, final_page + 6)[0] == 1440 + 312
    print('PASS: 52 valid pages; FFmpeg decoded 48000 samples at 48000 Hz; lacing and partial granule verified')
