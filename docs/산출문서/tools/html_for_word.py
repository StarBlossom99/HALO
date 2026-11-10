"""테이블 명세서 HTML을 LibreOffice가 Word로 옮길 수 있는 모양으로 바꾼다.

LibreOffice는 CSS 테두리·배경·열 너비를 버리므로 HTML 속성으로 옮긴다. 사용법(macOS·Windows 같음):

    python docs/산출문서/tools/html_for_word.py "docs/산출문서/테이블명세서_세세한영재(MMDD).html" "<임시 폴더>/테이블명세서_세세한영재(MMDD).html"
    cd <임시 폴더>
    soffice --headless --infilter="HTML (StarWriter)" --convert-to "docx:MS Word 2007 XML" "테이블명세서_세세한영재(MMDD).html"

만든 .docx를 docs/산출문서/에 넣는다. 표지 배치는 HTML·PDF와 조금 다르다.
"""
import re, sys
s = open(sys.argv[1], encoding="utf-8").read()
# LibreOffice는 CSS 테두리·배경을 버리고 HTML 속성은 읽으므로 속성으로 옮긴다.
s = s.replace('<table class="grid">', '<table class="grid" border="1" cellspacing="0" cellpadding="3" width="100%">')
s = s.replace('<table class="spec">', '<table class="spec" border="1" cellspacing="0" cellpadding="2" width="100%">')
s = s.replace("<th>", '<th bgcolor="#a6a6a6">')
s = s.replace('<td class="h"', '<td bgcolor="#a6a6a6" class="h"')
# 스크립트 머리·본문을 1칸 표로 감싸 테두리를 남긴다(script-wrap 안에 든 것 포함).
s = re.sub(r'<div class="script-h">(.*?)</div><pre class="script[^"]*">(.*?)</pre>',
           lambda m: '<table border="1" cellspacing="0" cellpadding="3" width="100%"><tr><td bgcolor="#a6a6a6" align="center"><b>'
           + m.group(1) + "</b></td></tr><tr><td><pre>" + m.group(2) + "</pre></td></tr></table>", s, flags=re.S)
s = s.replace('<div class="bar"></div>', "<hr>")
# colgroup의 % 너비를 고정 폭으로 바꾼다.
s = re.sub(r"<colgroup>.*?</colgroup>",
           lambda m: "".join(f'<col width="{int(float(w) * 6.5)}">' for w in re.findall(r"width:([\d.]+)%", m.group(0))),
           s, flags=re.S)
s = s.replace('width="100%"', 'width="650"')
open(sys.argv[2], "w", encoding="utf-8").write(s)
print("tables", s.count('border="1"'), "pre", s.count("<pre>"))
