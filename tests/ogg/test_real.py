#!/usr/bin/env python3
"""Real encoder and independent decoder duration/alignment regression."""
import math, os, pathlib, struct, subprocess, tempfile
root = pathlib.Path(__file__).resolve().parents[2]
java = pathlib.Path(os.environ['JAVA_HOME']) / 'bin'
jar = os.environ['CONCENTUS_JAR']
with tempfile.TemporaryDirectory() as d:
    d = pathlib.Path(d)
    src = root / 'SaidIt/src/main/java/com/goodecho/app'
    subprocess.run([str(java/'javac'), '-cp', jar, '-d', str(d), str(src/'OpusFileWriter.java'), str(src/'OpusRingBuffer.java'), str(src/'CaptureTimeline.java'), str(root/'tests/ogg/RealFixture.java')], check=True)
    subprocess.run([str(java/'java'), '-cp', str(d)+os.pathsep+jar, 'com.goodecho.app.RealFixture', str(d)], check=True)
    for name, count, start, delay in [('pcm0',0,0,0), ('pcm960',960,0,0), ('pcm1440',1440,0,0), ('pcm1800',1800,0,0), ('pcm1920',1920,0,0), ('fresh',48000,0,312), ('cut',48000,19200,312)]:
        raw = d/(name+'.raw')
        subprocess.run(['ffmpeg','-v','error','-xerror','-i',str(d/(name+'.opus')),'-f','s16le',str(raw)], check=True)
        b = raw.read_bytes()
        assert len(b) == count*2, (name,len(b),count*2)
        if count > 1000:
            values = struct.unpack('<%dh' % count, b)
            # Ignore decoder warm-up; compare signal phase throughout both boundaries.
            for a, z in [(400, min(count, 700)), (max(400,count-300), count)]:
                ref = [math.sin(2*math.pi*437*(start+i-delay)/48000) for i in range(a,z)]
                corr = sum(values[i]*ref[i-a] for i in range(a,z))
                assert corr > 1000*(z-a), (name,a,corr)
    print('PASS: real Concentus PCM 0/960/1440/1800/1920 and fresh/cut packets 48000 samples; FFmpeg alignment and boundaries')
