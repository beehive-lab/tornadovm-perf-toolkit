# TornadoVM Performance Toolkit — desktop application

Native desktop window (pywebview) over the toolkit core. The UI is plain HTML/JS loaded from
local files; Python is called in-process through the pywebview bridge. No web server is started
and no network port is opened.

```bash
pip install ./packages/tornadovm-pulse ./packages/tornadoviz ./packages/tornado-perf-core ./app
tornadovm-perf-toolkit
```

On Linux, pywebview uses the system GTK WebKit (install `python3-gi`, `gir1.2-webkit2-4.1`)
or Qt; see the main README for details.
