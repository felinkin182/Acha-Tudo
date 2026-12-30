import base64,subprocess,pathlib
root=pathlib.Path(subprocess.check_output(['npm','root','-g'],text=True).strip())/'pdfjs-dist/legacy/build'
b=lambda n:base64.b64encode((root/n).read_bytes()).decode()
t=pathlib.Path('template.html').read_text()
t=t.replace('/*PDF*/',f'var PDF_LIB="{b("pdf.min.mjs")}",PDF_WORKER="{b("pdf.worker.min.mjs")}";')
pathlib.Path('AchaTudo.html').write_text(t)
