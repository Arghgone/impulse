#!/usr/bin/env python3
"""
DNS Monitor control panel: a small local web page that runs the adb commands for you.

  Windows: double-click start_control.bat        Anywhere: python control_ui.py [--adb C:\\path\\adb.exe] [--port 8765]

Needs Python 3.8+ and adb (Android platform-tools) on PATH or given with --adb. No other packages.
It only listens on 127.0.0.1, every request needs this run's random token, and only the commands below can run.
"""
import argparse, json, math, os, re, secrets, subprocess, sys, time, webbrowser
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PKG = "com.dnslock.monitor"
SERVICE = PKG + "/" + PKG + ".ScreenWatchService"
URI = "content://com.dnslock.monitor.control"
DATA = "/sdcard/Android/data/" + PKG + "/files"
HERE = os.path.dirname(os.path.abspath(__file__))
ADB = "adb"

# every setting the page may change: key -> kind
KEYS = {}
for k in ("armed dotReserveSpace dotWarn1 dotWarn2 dotBlank dotOverlay warnKeepsText").split():
    KEYS[k] = "bool"
for k in ("posYdp posXdp landscapePosDp insetDp paddingDp sizeOverlay sizeWarn1 sizeWarn2 dotDp opacity "
          "shadowRadiusDp cornerDp maxLengthDp breatheAmount strokeDp").split():
    KEYS[k] = "float"
for k in "breatheMs blipCount blipMs shadowPasses".split():
    KEYS[k] = "int"
for k in "textOverlay textBlank textWarn1 textWarn2".split():
    KEYS[k] = "text"
for k in "textColor bgColor shadowColor dotColOverlay dotColWarn1 dotColWarn2 dotColBlank".split():
    KEYS[k] = "color"
CHOICES = {"edge": ["right", "left", "top", "bottom"], "textRotation": ["auto", "0", "90", "-90"],
           "landscapeEdge": ["same", "right", "left", "top", "bottom"]}
for k in CHOICES:
    KEYS[k] = "choice"


def run(args, timeout=60, raw=False):
    try:
        p = subprocess.run([ADB] + args, capture_output=True, timeout=timeout)
    except FileNotFoundError:
        return False, "adb was not found. Install Android platform-tools and add it to PATH, or start with --adb C:\\path\\adb.exe"
    except subprocess.TimeoutExpired:
        return False, "adb timed out"
    out = p.stdout if raw else (p.stdout + p.stderr).decode("utf-8", "replace").strip()
    return p.returncode == 0, out


def q(s):
    return "'" + s.replace("'", "'\\''") + "'"


def content_call(method, arg=None, value=None):
    cmd = "content call --uri %s --method %s" % (URI, method)
    if arg is not None:
        cmd += " --arg " + q(str(arg))
    if value is not None:
        cmd += " --extra " + q("value:s:" + value)
    return run(["shell", cmd])


def validate(key, value):
    kind = KEYS.get(key)
    if kind is None:
        raise ValueError("unknown setting: " + str(key))
    if kind == "bool":
        if value not in (True, False, "true", "false"):
            raise ValueError("true or false only")
        return "true" if value in (True, "true") else "false"
    if kind in ("float", "int"):
        f = float(value)
        if not math.isfinite(f) or abs(f) > 100000:
            raise ValueError("number out of range")
        return str(int(round(f))) if kind == "int" else repr(round(f, 3))
    if kind == "color":
        if not re.fullmatch(r"#([0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})", str(value)):
            raise ValueError("colour must look like #RRGGBB or #AARRGGBB")
        return str(value).upper()
    if kind == "choice":
        if str(value) not in CHOICES[key]:
            raise ValueError("not an allowed choice")
        return str(value)
    s = str(value)
    if len(s) > 60 or any(ord(c) < 32 for c in s):
        raise ValueError("text must be one short line")
    return s if s else "@empty"


def read_config():
    ok, out = run(["exec-out", "cat", DATA + "/config.json"], raw=True)
    if not ok:
        return None
    try:
        return json.loads(out.decode("utf-8"))
    except Exception:
        return None


def do_action(name, body):
    if name == "devices":
        return run(["devices"])
    if name == "install":
        path = str(body.get("path", "")).strip().strip('"')
        if not path.lower().endswith(".apk") or not os.path.isfile(path):
            return False, "Type the full path of app-debug.apk (file not found: %s)" % path
        return run(["install", "-r", path], timeout=180)
    if name in ("acc_on", "acc_off"):
        ok, cur = run(["shell", "settings", "get", "secure", "enabled_accessibility_services"])
        if not ok:
            return False, cur
        items = [] if cur in ("", "null") else [x for x in cur.split(":") if x]
        items = [x for x in items if x != SERVICE]
        if name == "acc_on":
            items.append(SERVICE)
        new = ":".join(items)
        ok1, o1 = run(["shell", "settings", "put", "secure", "enabled_accessibility_services", new if new else "''"])
        ok2, o2 = run(["shell", "settings", "put", "secure", "accessibility_enabled", "1" if (new or name == "acc_on") else "0"])
        return ok1 and ok2, ("accessibility services now: " + (new or "(none)") + "\n" + o1 + o2).strip()
    if name == "open_acc":
        return run(["shell", "am", "start", "-a", "android.settings.ACCESSIBILITY_SETTINGS"])
    if name == "open_info":
        return run(["shell", "am", "start", "-a", "android.settings.APPLICATION_DETAILS_SETTINGS", "-d", "package:" + PKG])
    if name == "backup":
        cfg = read_config()
        if cfg is None:
            return False, "could not read config.json from the phone"
        os.makedirs(os.path.join(HERE, "backups"), exist_ok=True)
        f = os.path.join(HERE, "backups", "config_%s.json" % datetime.now().strftime("%Y%m%d_%H%M%S"))
        json.dump(cfg, open(f, "w", encoding="utf-8"), indent=2, ensure_ascii=False)
        return True, "saved " + f
    if name == "restore":
        d = os.path.join(HERE, "backups")
        files = sorted(x for x in os.listdir(d)) if os.path.isdir(d) else []
        if not files:
            return False, "no backups yet (press Back up config first)"
        f = os.path.join(d, files[-1])
        ok, out = run(["push", f, DATA + "/config.json"])
        if ok:
            content_call("reload")
        return ok, "restored " + f + "\n" + out
    if name == "pull":
        dest = str(body.get("dest", "")).strip().strip('"') or os.path.join(HERE, "monitor-data")
        return run(["pull", DATA, dest], timeout=300)
    if name == "call":
        method = str(body.get("method", ""))
        if method not in ("status", "reload", "unlock", "pause", "resume", "reset", "simulate"):
            return False, "not allowed"
        arg = None
        if method == "simulate":
            arg = str(body.get("arg", "off"))
            if arg != "off" and not re.fullmatch(r"(0|1|0?\.\d+|1\.0+)(,(0|1|0?\.\d+|1\.0+))*", arg):
                return False, "use numbers from 0 to 1 separated by commas, or off"
        return content_call(method, arg)
    return False, "unknown action"


PAGE = r"""<!doctype html><html><head><meta charset="utf-8"><title>DNS Monitor control</title>
<style>
body{font-family:system-ui,"Segoe UI",Arial,sans-serif;margin:16px auto;max-width:960px;padding:0 12px;color:#222}
h1{font-size:20px} h2{font-size:15px;margin:18px 0 6px;border-bottom:1px solid #ddd;padding-bottom:3px}
.row{display:flex;gap:10px;align-items:center;margin:5px 0} .row>label{width:190px;flex:none}
.row input[type=range]{flex:1} .val{width:56px;text-align:right;font-family:Consolas,monospace}
button{padding:6px 10px;margin:2px 4px 2px 0;cursor:pointer} input[type=text]{flex:1;padding:4px}
#log{width:100%;height:200px;font-family:Consolas,monospace;font-size:12px;background:#111;color:#cfc}
.warn{background:#fff3cd;padding:6px 10px;border-radius:6px;font-size:13px}
</style></head><body>
<h1>DNS Monitor control panel</h1>
<div class="warn">Changes are sent to the phone as you move a control. Turning <b>armed</b> on makes warn 2 (Home) and the lock real.</div>

<h2>1. Phone and install</h2>
<div class="row"><button onclick="act('devices')">Check phone connection</button>
<button onclick="act('open_acc')">Open Accessibility settings on phone</button>
<button onclick="act('open_info')">Open app info (Allow restricted settings)</button></div>
<div class="row"><label>APK file</label><input type="text" id="apk" placeholder="C:\Users\you\Downloads\app-debug.apk">
<button onclick="act('install',{path:$('apk').value})">Install / update</button></div>
<div class="row"><button onclick="act('acc_on')">Switch accessibility ON (adb)</button>
<button onclick="act('acc_off')">Switch accessibility OFF</button></div>

<h2>2. Actions</h2>
<div class="row"><button onclick="call('status')">Status</button><button onclick="call('reload')">Reload config</button>
<button onclick="call('unlock')">Unlock</button><button onclick="call('pause')">Pause</button>
<button onclick="call('resume')">Resume</button>
<button onclick="if(confirm('Reset meter, overlay, lockout AND the lock escalation history?'))call('reset')">Reset</button></div>
<div class="row"><label>Simulate scores</label><input type="text" id="sim" value="0.95,0.95,0.95,0.95,0.95,0.95,0.95">
<button onclick="call('simulate',$('sim').value)">Run</button><button onclick="call('simulate','off')">Clear</button></div>
<div class="row"><button onclick="$('sim').value='0.95,0.95,0.95,0.95,0.95,0.95,0.95'">explicit preset</button>
<button onclick="$('sim').value='0.8,0.8,0.8,0.8,0.8,0.8,0.8'">suggestive preset</button>
<button onclick="$('sim').value='0.95,0.1,0.1,0.1,0.1,0.1'">single false hit preset</button></div>

<h2>3. Live look and behaviour</h2>
<div class="row"><button onclick="loadCfg()">Reload values from phone</button>
<button onclick="act('backup')">Back up config</button><button onclick="act('restore')">Restore last backup</button></div>
<div id="controls"></div>

<h2>4. Files from the phone</h2>
<div class="row"><label>Save to folder</label><input type="text" id="dest" placeholder="leave empty = monitor-data next to this script">
<button onclick="act('pull',{dest:$('dest').value})">Copy logs and captures</button></div>

<h2>Output</h2><textarea id="log" readonly></textarea>
<script>
const TOKEN="__TOKEN__", $=id=>document.getElementById(id);
const CONTROLS=[
 {g:"Placement",items:[
  {k:"edge",t:"select",o:["right","left","top","bottom"]},{k:"textRotation",t:"select",o:["auto","0","90","-90"]},
  {k:"posYdp",t:"range",min:0,max:1400,step:1},{k:"posXdp",t:"range",min:0,max:1400,step:1},
  {k:"landscapePosDp",t:"range",min:-1,max:1400,step:1},{k:"insetDp",t:"range",min:-30,max:40,step:1},
  {k:"paddingDp",t:"range",min:0,max:20,step:1}]},
 {g:"Text",items:[
  {k:"textOverlay",t:"text"},{k:"textBlank",t:"text"},{k:"textColor",t:"color"},
  {k:"sizeOverlay",t:"range",min:3,max:30,step:0.5},{k:"sizeWarn1",t:"range",min:3,max:30,step:0.5},
  {k:"sizeWarn2",t:"range",min:3,max:30,step:0.5},{k:"opacity",t:"range",min:0,max:1,step:0.05},
  {k:"shadowRadiusDp",t:"range",min:0,max:10,step:0.5}]},
 {g:"Dot",items:[
  {k:"dotDp",t:"range",min:2,max:30,step:1},{k:"dotReserveSpace",t:"bool"},{k:"dotWarn1",t:"bool"},
  {k:"dotWarn2",t:"bool"},{k:"dotBlank",t:"bool"}]},
 {g:"Lock",items:[{k:"armed",t:"bool"}]}];
const els={}, timers={};
function log(s){const l=$("log");l.value+=s+"\n";l.scrollTop=l.scrollHeight}
async function api(path,body){
  try{const r=await fetch(path,{method:body?"POST":"GET",headers:{"X-Token":TOKEN,"Content-Type":"application/json"},body:body?JSON.stringify(body):undefined});
      return await r.json()}catch(e){return{ok:false,output:String(e)}}}
async function act(name,extra){log("> "+name);const r=await api("/api/action",Object.assign({name:name},extra||{}));log((r.ok?"":"ERROR: ")+r.output)}
async function call(method,arg){log("> "+method+(arg?" "+arg:""));const r=await api("/api/action",{name:"call",method:method,arg:arg});log((r.ok?"":"ERROR: ")+r.output)}
function hex6(c){return "#"+String(c).replace("#","").slice(-6)}
function build(){
  const root=$("controls");
  for(const g of CONTROLS){
    const h=document.createElement("h2");h.textContent=g.g;h.style.fontSize="13px";root.appendChild(h);
    for(const it of g.items){
      const row=document.createElement("div");row.className="row";
      const lab=document.createElement("label");lab.textContent=it.k;row.appendChild(lab);
      let inp,val=null;
      if(it.t==="select"){inp=document.createElement("select");for(const o of it.o){const op=document.createElement("option");op.value=o;op.textContent=o;inp.appendChild(op)}}
      else if(it.t==="range"){inp=document.createElement("input");inp.type="range";inp.min=it.min;inp.max=it.max;inp.step=it.step;val=document.createElement("span");val.className="val"}
      else if(it.t==="bool"){inp=document.createElement("input");inp.type="checkbox"}
      else if(it.t==="color"){inp=document.createElement("input");inp.type="color"}
      else{inp=document.createElement("input");inp.type="text"}
      row.appendChild(inp);if(val)row.appendChild(val);root.appendChild(row);
      els[it.k]={inp:inp,val:val,t:it.t};
      const send=()=>{
        let v;
        if(it.t==="bool")v=inp.checked;else if(it.t==="color")v="#FF"+inp.value.slice(1).toUpperCase();else v=inp.value;
        if(val)val.textContent=inp.value;
        if(it.k==="armed"&&v===true&&!confirm("Arm the lock? Warn 2 will send you Home and the lock will be real."))
          {inp.checked=false;return}
        clearTimeout(timers[it.k]);
        timers[it.k]=setTimeout(async()=>{const r=await api("/api/set",{key:it.k,value:v});log((r.ok?"set ":"ERROR ")+it.k+" = "+v+(r.ok?"":" : "+r.output))},it.t==="range"||it.t==="text"?350:0)};
      inp.addEventListener(it.t==="range"||it.t==="text"?"input":"change",send);
    }}}
async function loadCfg(){
  const r=await api("/api/config");
  if(!r.ok){log("ERROR: "+r.output);return}
  for(const k in els){
    if(!(k in r.config))continue;const e=els[k],v=r.config[k];
    if(e.t==="bool")e.inp.checked=!!v;else if(e.t==="color")e.inp.value=hex6(v);else e.inp.value=v;
    if(e.val)e.val.textContent=e.inp.value}
  log("values loaded from the phone")}
build();loadCfg();
</script></body></html>"""


class Handler(BaseHTTPRequestHandler):
    token = ""
    port = 0

    def log_message(self, *a):
        pass

    def _send(self, code, data, ctype="application/json"):
        raw = data if isinstance(data, bytes) else data.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", ctype + "; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(raw)

    def _host_ok(self):
        return self.headers.get("Host", "") in ("127.0.0.1:%d" % self.port, "localhost:%d" % self.port)

    def _authed(self):
        return self._host_ok() and secrets.compare_digest(self.headers.get("X-Token", ""), self.token)

    def do_GET(self):
        if not self._host_ok():
            return self._send(403, "{}")
        if self.path == "/":
            return self._send(200, PAGE.replace("__TOKEN__", self.token), "text/html")
        if self.path == "/api/config":
            if not self._authed():
                return self._send(403, '{"ok":false,"output":"bad token"}')
            cfg = read_config()
            if cfg is None:
                return self._send(200, json.dumps({"ok": False, "output": "could not read config.json from the phone (is the app installed and accessibility on?)"}))
            return self._send(200, json.dumps({"ok": True, "config": cfg}))
        self._send(404, "{}")

    def do_POST(self):
        if not self._authed():
            return self._send(403, '{"ok":false,"output":"bad token"}')
        try:
            n = int(self.headers.get("Content-Length", "0"))
            body = json.loads(self.rfile.read(min(n, 20000)) or b"{}")
        except Exception:
            return self._send(400, '{"ok":false,"output":"bad request"}')
        if self.path == "/api/set":
            try:
                value = validate(body.get("key"), body.get("value"))
            except Exception as e:
                return self._send(200, json.dumps({"ok": False, "output": str(e)}))
            ok, out = content_call("set", body["key"], value)
            if "error" in out.lower():
                ok = False
            return self._send(200, json.dumps({"ok": ok, "output": out}))
        if self.path == "/api/action":
            ok, out = do_action(str(body.get("name", "")), body)
            return self._send(200, json.dumps({"ok": ok, "output": out}))
        self._send(404, "{}")


def main():
    global ADB
    ap = argparse.ArgumentParser()
    ap.add_argument("--adb", default="adb")
    ap.add_argument("--port", type=int, default=8765)
    ap.add_argument("--no-browser", action="store_true")
    a = ap.parse_args()
    ADB = a.adb
    Handler.token = secrets.token_urlsafe(24)
    Handler.port = a.port
    srv = ThreadingHTTPServer(("127.0.0.1", a.port), Handler)
    url = "http://127.0.0.1:%d/" % a.port
    print("Control panel running at", url, "(close this window to stop)")
    if not a.no_browser:
        webbrowser.open(url)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
