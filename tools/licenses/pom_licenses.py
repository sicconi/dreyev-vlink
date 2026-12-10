import glob, os, re, sys, xml.etree.ElementTree as ET
C=os.path.expanduser('~/.gradle/caches/modules-2/files-2.1')
def pom(g,a,v):
    f=glob.glob(f'{C}/{g}/{a}/{v}/*/{a}-{v}.pom')
    return f[0] if f else None
def strip(t):
    for e in t.iter():
        if '}' in e.tag: e.tag=e.tag.split('}')[1]
    return t
def info(g,a,v,depth=0):
    p=pom(g,a,v)
    if not p or depth>4: return None,None,None
    try: r=strip(ET.parse(p).getroot())
    except Exception: return None,None,None
    lic=[(l.findtext('name') or '').strip() for l in r.findall('licenses/license')]
    url=[(l.findtext('url') or '').strip() for l in r.findall('licenses/license')]
    name=(r.findtext('name') or a).strip()
    if not lic:
        par=r.find('parent')
        if par is not None:
            _,lic2,url2=info(par.findtext('groupId'),par.findtext('artifactId'),par.findtext('version'),depth+1)
            if lic2: lic,url=lic2,url2
    return name,lic,url
best={}
for line in open('deps.txt'):
    g,a,v=line.strip().split(':')[:3]
    k=(g,a)
    if k not in best or [int(x) if x.isdigit() else 0 for x in re.split(r'[.-]',v)] > [int(x) if x.isdigit() else 0 for x in re.split(r'[.-]',best[k])]: best[k]=v
for (g,a),v in sorted(best.items()):
    n,l,u=info(g,a,v)
    print('\t'.join([g,a,v,n or '', ' | '.join(l or ['?']), ' | '.join(u or [''])]))
