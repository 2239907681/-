"""Exercise additional identities only in a temporary host-side test directory."""
import json
from pathlib import Path
import subprocess
import tempfile
import runpy
from xml.etree import ElementTree as ET

root=Path(__file__).resolve().parents[1]
gen=runpy.run_path(str(root/'tools/usb_pairs.py'))
rows=[['303A','4010','4015'],['ABCD','0003','0004'],['ABCD','0005','0006'],['ABCD','0004','0007']]
for invalid in [['303A','1001','0005'],['ABCD','0003','1234'],['1234','1111','1111'],['0000','0001','0002']]:
    try: gen['validate'](rows+[invalid])
    except ValueError: pass
    else: raise AssertionError(invalid)
with tempfile.TemporaryDirectory() as td:
    tmp=Path(td)
    for path,text in gen['generate'](root,root.parent/'ESP32-p4',rows):
        (tmp/path.name).write_text(text)
        if path.suffix=='.xml':
            assert [(int(t.get('vendor-id')),int(t.get('product-id'))) for t in ET.fromstring(text)] == list(dict.fromkeys((v,p) for v,a,i in gen['validate'](rows) for p in (a,i)))
    (tmp/'check.c').write_text('''#include "usb_pairs.h"
#include <assert.h>
int main(void){
 assert(USB_PAIR_COUNT==4 && usb_pair_mode(0xabcd,4)==3 && usb_pair_mode(0xabcd,3)==0 && usb_pair_mode(0xabcd,6)==1);
 assert(usb_pair_mode(0x303a,3)<0 && usb_pair_mode(0xabcd,0x4010)<0);
}''')
    (tmp/'Check.java').write_text('''package com.diy.keymapper;
class Check {public static void main(String[] args) {
 if(UsbPairs.mode(0xabcd,4)!=3 || UsbPairs.mode(0xabcd,3)!=0 || UsbPairs.mode(0xabcd,6)!=1 || UsbPairs.mode(0xabcd,0x4010)!=-1) throw new AssertionError();
}}''')
    java=root/'.tools/android/jdk/Contents/Home/bin'
    for cmd in [['cc','check.c','-o','check'],['./check'],[java/'javac','-d','.','UsbPairs.java','Check.java'],[java/'java','com.diy.keymapper.Check']]:
        subprocess.run(cmd,cwd=td,check=True)
    subprocess.run(['node','-e',"""
const h=require('fs').readFileSync('index.html','utf8'),assert=require('assert');
const js=h.split('<script>')[1].split('</script>')[0];
new Function(js);
const part=js.slice(js.indexOf('const profiles='),js.indexOf('function displayTable'));
const decode=new Function(part+'; return decode')();
const data=Buffer.from([67,72,89,66,1,24,2,1,1,3,0,0,...Array(12).fill(1)]);
const sample=()=>decode({info:data.toString('base64'),vid:0xabcd,pid:6,serial:'B-0123456789ABCDEF'});
assert.equal(sample().fields.mode,'iOS');assert(!sample().warnings.length);
data[7]=0;assert(sample().warnings.length);
for(const ios of [0,1]){
 data[7]=ios;
 const r=decode({info:data.toString('base64'),vid:0xabcd,pid:4,serial:'B-0123456789ABCDEF'});
 assert(!r.warnings.length);assert.equal(r.fields.mode,ios?'iOS':'Android');
}
assert.equal(decode({vid:0xabcd,pid:4}).fields.mode,'模式待確認');
data[6]=3;assert(!sample().fields.board);
"""],cwd=td,check=True)
print('Simulated USB pair selection and matching passed')
