"""Structural check of a FIT file: header, both CRCs, every definition and data message walked to the
exact end of the data section, timer events decoded and checked against record timestamps.
Also prints every lap (trigger, distance, elapsed time) and the session start against the first
record, for the lap and "forgot to start" end-to-end checks.
Usage: python3 fitcheck.py ride.fit"""
import struct, sys
CRC=[0x0000,0xCC01,0xD801,0x1400,0xF001,0x3C00,0x2800,0xE401,0xA001,0x6C00,0x7800,0xB401,0x5000,0x9C01,0x8801,0x4400]
def crc16(data, crc=0):
    for b in data:
        t=CRC[crc&0xF]; crc=(crc>>4)&0x0FFF; crc^=t^CRC[b&0xF]
        t=CRC[crc&0xF]; crc=(crc>>4)&0x0FFF; crc^=t^CRC[(b>>4)&0xF]
    return crc
def check(path):
    d=open(path,'rb').read(); problems=[]
    hs=d[0]; assert hs in (12,14), f"header size {hs}"
    data_size=struct.unpack_from('<I',d,4)[0]
    if d[8:12]!=b'.FIT': problems.append("no .FIT tag")
    if hs==14:
        hc=struct.unpack_from('<H',d,12)[0]
        if hc not in (0, crc16(d[:12])): problems.append("header CRC wrong")
    if len(d)!=hs+data_size+2: problems.append(f"length {len(d)} != header {hs} + data {data_size} + 2")
    if crc16(d[:hs+data_size])!=struct.unpack_from('<H',d,hs+data_size)[0]: problems.append("file CRC wrong")
    pos=hs; end=hs+data_size; defs={}; counts={}; events=[]; rec_ts=[]; order=[]; laps=[]; session={}
    while pos<end:
        h=d[pos]; pos+=1
        if h&0x80:  # compressed timestamp data message
            lt=(h>>5)&0x3
            if lt not in defs: problems.append(f"data for undefined local type {lt} at {pos}"); break
            pos+=defs[lt]['size']; continue
        lt=h&0x0F
        if h&0x40:
            arch=d[pos+1]; g=struct.unpack_from('<H' if arch==0 else '>H',d,pos+2)[0]; n=d[pos+4]; pos+=5
            fields=[(d[pos+3*i],d[pos+3*i+1],d[pos+3*i+2]) for i in range(n)]; pos+=3*n
            if h&0x20:
                nd=d[pos]; pos+=1+3*nd
            defs[lt]={'g':g,'fields':fields,'size':sum(f[1] for f in fields),'arch':arch}
            for num,size,bt in fields:
                base={0x00:1,0x01:1,0x02:1,0x83:2,0x84:2,0x85:4,0x86:4,0x07:1,0x88:4,0x89:8,0x0A:1,0x8B:2,0x8C:4,0x0D:1,0x8E:8,0x8F:8,0x90:8}.get(bt)
                if base is None: problems.append(f"msg {g} field {num}: unknown base type {bt:#x}")
                elif size%base: problems.append(f"msg {g} field {num}: size {size} not a multiple of {base}")
        else:
            if lt not in defs: problems.append(f"data for undefined local type {lt} at {pos}"); break
            df=defs[lt]; g=df['g']; counts[g]=counts.get(g,0)+1; vals={}; p=pos
            for num,size,bt in df['fields']:
                raw=d[p:p+size]; p+=size
                if size in (1,2,4): vals[num]=int.from_bytes(raw,'little' if df['arch']==0 else 'big')
            pos+=df['size']
            if g==20 and 253 in vals: rec_ts.append(vals[253]); order.append(('rec',vals[253]))
            if g==21: events.append((vals.get(253),vals.get(0),vals.get(1))); order.append(('evt',vals.get(253)))
            if g==19: laps.append(vals)
            if g==18: session=vals
    if pos!=end: problems.append(f"walk ended at {pos}, data section ends at {end}")
    names={0:'file_id',18:'session',19:'lap',20:'record',21:'event',23:'device_info',34:'activity',49:'file_creator'}
    print(path); print("  bytes",len(d),"messages",{names.get(k,k):v for k,v in sorted(counts.items())})
    ts=[t for _,t in order if t is not None]
    if any(b<a for a,b in zip(ts,ts[1:])): problems.append("record/event timestamps go backwards")
    et={0:'start',4:'stop_all',1:'stop',9:'stop_disable_all'}
    timer=[(t,et.get(ty,ty)) for t,ev,ty in events if ev==0]
    print("  timer events",[(t-ts[0] if t and ts else t,k) for t,k in timer])
    kinds=[k for _,k in timer]
    if kinds:
        if kinds[0]!='start': problems.append("first timer event is not start")
        if any(a==b for a,b in zip(kinds,kinds[1:])): problems.append("two timer events of the same kind in a row")
        if kinds[-1]=='start': problems.append("file ends with the timer running")
    trig={0:'manual',1:'time',2:'distance',7:'session_end'}
    for i,l in enumerate(laps):
        dist=l.get(9); el=l.get(7)
        print(f"  lap {i+1}: trigger={trig.get(l.get(24),l.get(24))} distance={dist/100 if dist is not None else None} m elapsed={el/1000 if el is not None else None} s")
    if rec_ts and session.get(2) is not None:
        print(f"  session start {session.get(2)} first record {rec_ts[0]} ({rec_ts[0]-session.get(2)} s after start) records {len(rec_ts)}")
    print("  RESULT:", "OK" if not problems else "PROBLEMS: "+"; ".join(problems)); return not problems
ok=all([check(p) for p in sys.argv[1:]]); sys.exit(0 if ok else 1)
