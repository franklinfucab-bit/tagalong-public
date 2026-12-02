package org.ee475.tagalong.net

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Minimal LAN HTTP server, runs only while the user has it switched on.
 *  - GET  /<path>            : browse/download files under [root] (the app's own external files folder).
 *  - GET  /upload            : upload page.
 *  - POST /upload?name=<file>: raw request body (the file itself) is written to root/uploads/<name>.
 * Uploads can only create NEW files in root/uploads (never overwrite, never outside root); no deletes.
 */
class FileServer(private val root: File, private val port: Int = 8080) {
    @Volatile private var server: ServerSocket? = null

    /** Called (on a server thread) when an upload finishes, for the on-screen log. */
    var onUploaded: ((File) -> Unit)? = null

    val isRunning: Boolean get() = server != null
    val uploadDir: File get() = File(root, "uploads")

    fun start() {
        if (server != null) return
        val socket = ServerSocket(port)
        server = socket
        Thread({
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (_: Exception) { break }
                Thread({ handle(client) }, "file-server-client").start()
            }
        }, "file-server").start()
    }

    fun stop() {
        try { server?.close() } catch (_: Exception) {}
        server = null
    }

    fun urls(): List<String> = NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses.toList() }
        .filterIsInstance<Inet4Address>()
        .map { "http://${it.hostAddress}:$port/" }

    private fun handle(client: Socket) {
        client.use { s ->
            s.soTimeout = 30000
            // Read headers byte-wise so the request body (uploads) stays in the stream untouched.
            val input = BufferedInputStream(s.getInputStream(), 64 * 1024)
            val out = BufferedOutputStream(s.getOutputStream(), 64 * 1024)
            try {
                val requestLine = readLine(input) ?: return
                val headers = HashMap<String, String>()
                while (true) {
                    val h = readLine(input) ?: break
                    if (h.isEmpty()) break
                    val i = h.indexOf(':')
                    if (i > 0) headers[h.substring(0, i).trim().lowercase()] = h.substring(i + 1).trim()
                }
                val parts = requestLine.split(' ')
                if (parts.size < 2) return send(out, 400, "text/plain", "Bad request".toByteArray())
                val method = parts[0]
                val rawPath = parts[1]
                val path = URLDecoder.decode(rawPath.substringBefore('?'), "UTF-8").trimStart('/')
                val query = rawPath.substringAfter('?', "")

                val json = "application/json; charset=utf-8"
                when (path) {
                    "live", "live/" -> return send(out, 200, "text/html; charset=utf-8", LIVE_PAGE.toByteArray())
                    "live/stream.mjpg" -> return LiveStream.serve(out)
                    "api/status" -> return send(out, 200, json, Remote.statusJson().toByteArray())
                    "api/cmd" -> {
                        if (method != "POST") return send(out, 405, "text/plain", "POST only".toByteArray())
                        val q = query.split('&').associate {
                            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
                        }
                        return send(out, 200, json, Remote.command(q["t"] ?: "cv", q["c"] ?: "").toByteArray())
                    }
                }
                if (path == "upload") {
                    return when (method) {
                        "GET" -> send(out, 200, "text/html; charset=utf-8", UPLOAD_PAGE.toByteArray())
                        "POST" -> receiveUpload(input, out, headers, query)
                        else -> send(out, 405, "text/plain", "Method not allowed".toByteArray())
                    }
                }
                if (method != "GET") return send(out, 405, "text/plain", "Only GET".toByteArray())
                val canonicalRoot = root.canonicalFile
                val target = File(canonicalRoot, path).canonicalFile
                if (target != canonicalRoot && !target.path.startsWith(canonicalRoot.path + File.separator)) {
                    return send(out, 403, "text/plain", "Forbidden".toByteArray())
                }
                when {
                    target.isDirectory -> send(out, 200, "text/html; charset=utf-8", listing(canonicalRoot, target).toByteArray())
                    target.isFile -> sendFile(out, target)
                    else -> send(out, 404, "text/plain", "Not found".toByteArray())
                }
            } catch (_: IOException) {
                // client went away / timed out
            }
        }
    }

    private fun receiveUpload(input: InputStream, out: BufferedOutputStream, headers: Map<String, String>, query: String) {
        val length = headers["content-length"]?.toLongOrNull()
            ?: return send(out, 411, "text/plain", "Content-Length required".toByteArray())
        if (length <= 0 || length > MAX_UPLOAD) return send(out, 413, "text/plain", "File too large (max 8 GB)".toByteArray())
        val rawName = query.split('&').firstOrNull { it.startsWith("name=") }?.substringAfter("name=")
            ?.let { URLDecoder.decode(it, "UTF-8") } ?: "upload.bin"
        val dir = uploadDir.apply { mkdirs() }
        if (dir.usableSpace < length + 200L * 1024 * 1024) {
            return send(out, 507, "text/plain", "Not enough free space on phone".toByteArray())
        }
        val dest = uniqueFile(dir, safeName(rawName))
        val part = File(dir, dest.name + ".part")
        if (headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
            out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()); out.flush()
        }
        var remaining = length
        try {
            part.outputStream().buffered(256 * 1024).use { f ->
                val buf = ByteArray(256 * 1024)
                while (remaining > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                    if (n < 0) throw IOException("connection closed early")
                    f.write(buf, 0, n)
                    remaining -= n
                }
            }
        } catch (e: IOException) {
            part.delete()
            throw e
        }
        if (!part.renameTo(dest)) { part.delete(); return send(out, 500, "text/plain", "Rename failed".toByteArray()) }
        onUploaded?.invoke(dest)
        val json = "{\"saved\":\"uploads/${jsonEsc(dest.name)}\",\"bytes\":$length}"
        send(out, 200, "application/json; charset=utf-8", json.toByteArray())
    }

    private fun safeName(name: String): String {
        val base = name.replace('\\', '/').substringAfterLast('/')
            .replace(Regex("[\\u0000-\\u001f:*?\"<>|]"), "_").trim().trimStart('.')
        return base.take(120).ifEmpty { "upload.bin" }
    }

    private fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        val stem = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
        var i = 1
        while (f.exists() || File(dir, f.name + ".part").exists()) f = File(dir, "$stem-${i++}$ext")
        return f
    }

    private fun readLine(input: InputStream): String? {
        val b = ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c < 0) return if (b.size() == 0) null else b.toString("ISO-8859-1")
            if (c == '\n'.code) break
            if (c != '\r'.code) b.write(c)
            if (b.size() > 8192) throw IOException("header line too long")
        }
        return b.toString("ISO-8859-1")
    }

    private fun listing(root: File, dir: File): String {
        val rel = dir.relativeTo(root).invariantSeparatorsPath
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val rows = (dir.listFiles() ?: emptyArray()).filter { !it.name.endsWith(".part") }
            .sortedWith(compareBy({ !it.isDirectory }, { it.name })).joinToString("") { f ->
            val href = (if (rel.isEmpty()) "" else "$rel/") + f.name + if (f.isDirectory) "/" else ""
            val link = "/" + href.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
            val size = if (f.isDirectory) "" else "%.1f MB".format(f.length() / 1048576.0)
            "<tr><td><a href=\"$link\">${esc(f.name)}${if (f.isDirectory) "/" else ""}</a></td><td>$size</td><td>${fmt.format(Date(f.lastModified()))}</td></tr>"
        }
        val up = if (rel.isEmpty()) "" else "<p><a href=\"/${rel.substringBeforeLast('/', "")}\">↑ 上一级</a></p>"
        return "<!doctype html><meta charset=utf-8><meta name=viewport content='width=device-width'>" +
            "<title>Tagalong 文件</title><body style='font-family:sans-serif'><h3>Tagalong /${esc(rel)}</h3>" +
            "<p><a href='/live'><b>📷 实时画面 + 遥控</b></a> · <a href='/upload'>⬆ 上传文件</a></p>$up" +
            "<table cellpadding=6><tr><th align=left>名称</th><th>大小</th><th>修改时间</th></tr>$rows</table></body>"
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    private fun jsonEsc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun send(out: BufferedOutputStream, code: Int, type: String, body: ByteArray) {
        val reason = mapOf(200 to "OK", 400 to "Bad Request", 403 to "Forbidden", 404 to "Not Found",
            405 to "Method Not Allowed", 411 to "Length Required", 413 to "Payload Too Large",
            500 to "Internal Server Error", 507 to "Insufficient Storage")[code]
        out.write("HTTP/1.1 $code $reason\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(body)
        out.flush()
    }

    private fun sendFile(out: BufferedOutputStream, file: File) {
        val type = when (file.extension.lowercase()) {
            "json" -> "application/json"
            "mp4" -> "video/mp4"
            else -> "application/octet-stream"
        }
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${file.length()}\r\n" +
            "Content-Disposition: attachment; filename=\"${file.name}\"\r\nConnection: close\r\n\r\n").toByteArray())
        file.inputStream().use { it.copyTo(out, 64 * 1024) }
        out.flush()
    }

    companion object {
        private const val MAX_UPLOAD = 8L * 1024 * 1024 * 1024

        // Live view + remote buttons. The image is MJPEG with the overlay drawn on the phone;
        // status is polled once a second; buttons POST /api/cmd?t=<main|cv>&c=<id>.
        private val LIVE_PAGE = """<!doctype html><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'>
<title>Tagalong 实时</title>
<style>
:root{color-scheme:dark}body{margin:0;background:#111;color:#ddd;font:14px sans-serif}
#wrap{display:flex;flex-wrap:wrap;gap:12px;padding:12px}
#left{flex:1 1 640px;min-width:0}#right{flex:0 1 360px;min-width:260px}
#view{position:relative;background:#000;aspect-ratio:16/9;width:100%}
#img{width:100%;height:100%;object-fit:contain;display:block}
#cover{position:absolute;inset:0;display:none;align-items:center;justify-content:center;background:#000a;font-size:20px;text-align:center}
h4{margin:14px 0 6px;color:#aaa;font-weight:normal}
.btns{display:flex;flex-wrap:wrap;gap:6px}
button{background:#2a2f3a;color:#eee;border:1px solid #445;border-radius:6px;padding:10px 12px;font-size:14px;cursor:pointer}
button:hover:not(:disabled){background:#3a4152}button:disabled{opacity:.4;cursor:default}
button.on{background:#1f5130;border-color:#3a8}
pre{white-space:pre-wrap;background:#1a1a1a;padding:8px;border-radius:6px;margin:0;font:12px/1.45 monospace}
#msg{min-height:1.4em;color:#fc6;margin-top:8px}a{color:#8bf}
</style>
<div id=wrap><div id=left>
<div id=view><img id=img alt=''><div id=cover></div></div>
<div style='margin-top:6px'><button id=reconnect>重连画面</button> <span id=streamnote style='color:#888'></span></div>
<pre id=cvstats style='margin-top:8px'></pre>
</div><div id=right>
<div id=top></div>
<h4>声音罗盘（0° 在上，顺时针；蓝色 = 相机视野，标定后才有）</h4>
<canvas id=compass width=280 height=280 style='width:280px;height:280px;max-width:100%'></canvas>
<div id=ctext style='font:13px monospace;margin:4px 0'></div>
<h4>相机 + 融合界面</h4><div class=btns id=cvbtns></div>
<h4>主界面（声音采集）</h4><div class=btns id=mainbtns></div>
<div id=msg></div>
<h4>声音</h4><pre id=mainstats></pre>
<p><a href='/'>文件</a> · <a href='/cv-logs/'>cv-logs/</a></p>
</div></div>
<script>
const ${'$'}=id=>document.getElementById(id);
let screen='',busy=false,stale=0,restarts=0;
function startImg(){${'$'}('img').src='/live/stream.mjpg?'+Date.now();stale=0;}
${'$'}('img').onerror=()=>setTimeout(startImg,2000);
${'$'}('reconnect').onclick=()=>{restarts++;startImg();};
startImg();
// Watchdog: a dropped MJPEG connection just freezes the <img> without any event, so reconnect when
// the phone reports no viewer / no fresh frame while the camera screen is open.
function watchdog(s){
  if(s.screen=='cv'&&(s.viewers==0||s.frame_age_ms<0||s.frame_age_ms>4000)){
    if(++stale>=4){restarts++;startImg();}
  }else stale=0;
  ${'$'}('streamnote').textContent=restarts?('已自动重连 '+restarts+' 次'):'';
}
function compass(c){
  const cv=${'$'}('compass'),g=cv.getContext('2d'),W=cv.width,cx=W/2,cy=W/2,R=W/2-24;
  g.clearRect(0,0,W,W);
  const P=(a,r)=>[cx+r*Math.sin(a*Math.PI/180),cy-r*Math.cos(a*Math.PI/180)];
  if(c.camera_center!=null){g.fillStyle='rgba(60,140,255,.22)';g.beginPath();g.moveTo(cx,cy);
    const a0=(c.camera_center-c.hfov/2-90)*Math.PI/180,a1=(c.camera_center+c.hfov/2-90)*Math.PI/180;
    g.arc(cx,cy,R,a0,a1);g.closePath();g.fill();
    g.strokeStyle='rgba(90,160,255,.8)';g.setLineDash([4,4]);g.beginPath();g.moveTo(cx,cy);g.lineTo(...P(c.camera_center,R));g.stroke();g.setLineDash([]);}
  g.strokeStyle='#555';g.lineWidth=1;g.beginPath();g.arc(cx,cy,R,0,7);g.stroke();
  g.beginPath();g.arc(cx,cy,R/2,0,7);g.stroke();
  g.fillStyle='#999';g.font='12px sans-serif';g.textAlign='center';g.textBaseline='middle';
  for(let a=0;a<360;a+=30){const[x1,y1]=P(a,R-5),[x2,y2]=P(a,R);g.beginPath();g.moveTo(x1,y1);g.lineTo(x2,y2);g.stroke();
    if(a%90==0){const[x,y]=P(a,R+13);g.fillText(a+'°',x,y);}}
  const ds=c.doa||[];let last=null,lastAny=ds.length?ds[ds.length-1]:null;
  for(const d of ds){if(!d.valid||d.angle==null)continue;last=d;
    const al=Math.max(.12,1-d.age/6);g.fillStyle='rgba(255,150,40,'+al+')';const[x,y]=P(d.angle,R*.82);
    g.beginPath();g.arc(x,y,5,0,7);g.fill();}
  if(last){const fresh=last.age<1.5;g.strokeStyle=fresh?'#ff4040':'#777';g.lineWidth=4;g.beginPath();g.moveTo(cx,cy);
    g.lineTo(...P(last.angle,R*.95));g.stroke();g.lineWidth=1;}
  g.fillStyle='#ddd';g.beginPath();g.arc(cx,cy,3,0,7);g.fill();
  const nv=ds.filter(d=>d.valid).length;
  let t=(c.flip?'翻转：开':'翻转：关')+' · 6 s 内有效 '+nv+'/'+ds.length;
  if(lastAny)t+='\n最新：'+(lastAny.valid?(lastAny.angle.toFixed(1)+'°  conf '+(lastAny.conf==null?'-':lastAny.conf.toFixed(2))):('无效 '+lastAny.reason))+'  ('+lastAny.age.toFixed(1)+' s 前)';
  else t+='\n没有声音结果（采集或 RX4 没开？）';
  if(c.camera_center!=null)t+='\n相机中心 '+(((c.camera_center%360)+360)%360).toFixed(0)+'°'+(c.camera_mirror?'（镜像）':'');
  ${'$'}('ctext').style.whiteSpace='pre';${'$'}('ctext').textContent=t;
}
function btns(el,target,list){
  const key=JSON.stringify(list)+busy;if(el.dataset.key===key)return;el.dataset.key=key;
  el.innerHTML='';
  for(const b of list){const x=document.createElement('button');x.textContent=b.label;x.disabled=!b.enabled||busy;
    if(b.on)x.className='on';x.onclick=()=>cmd(target,b.id);el.appendChild(x);}
}
async function cmd(t,c){busy=true;${'$'}('msg').textContent='发送中…';
  try{const r=await (await fetch('/api/cmd?t='+t+'&c='+encodeURIComponent(c),{method:'POST'})).json();${'$'}('msg').textContent=r.msg;}
  catch(e){${'$'}('msg').textContent='发送失败：'+e;}
  busy=false;poll(true);}
async function poll(once){
  try{const s=await (await fetch('/api/status',{cache:'no-store'})).json();
    if(s.error)throw s.error;
    screen=s.screen;
    ${'$'}('top').textContent='版本 '+s.version+' · 当前界面：'+(s.screen=='cv'?'相机融合':'主界面')+' · 观看 '+s.viewers;
    const cover=${'$'}('cover');
    if(s.screen!='cv'){cover.style.display='flex';cover.textContent='相机界面没打开 —— 点右边"打开相机界面"';}
    else if(s.frame_age_ms<0||s.frame_age_ms>3000){cover.style.display='flex';cover.textContent='等待画面…';}
    else cover.style.display='none';
    btns(${'$'}('cvbtns'),'cv',s.cv?s.cv.buttons:[]);
    btns(${'$'}('mainbtns'),'main',s.main?s.main.buttons:[]);
    ${'$'}('cvstats').textContent=s.cv?s.cv.stats:'';
    ${'$'}('mainstats').textContent=s.main?[s.main.status,s.main.result,s.main.stats,s.main.trial,s.main.log].filter(x=>x).join('\n\n'):'';
    if(s.main&&s.main.compass)compass(s.main.compass);
    if(!once)watchdog(s);
  }catch(e){${'$'}('top').textContent='连不上手机：'+e;}
  if(!once)setTimeout(poll,500);
}
poll();
</script>"""

        // Sends each chosen file as the raw POST body (no multipart), one at a time, with progress.
        private val UPLOAD_PAGE = """<!doctype html><meta charset=utf-8><meta name=viewport content='width=device-width'>
<title>Tagalong 上传</title><body style='font-family:sans-serif;max-width:640px;margin:16px'>
<h3>上传到 Tagalong</h3>
<p>文件会存到 App 的 <code>uploads/</code> 文件夹，不会覆盖已有文件。上传时请保持 Tagalong 在前台、屏幕常亮。</p>
<input type=file id=f multiple accept='video/*,*/*'> <button id=go>上传</button>
<div id=log style='margin-top:12px;white-space:pre-wrap;font-family:monospace'></div>
<p><a href='/uploads/'>查看 uploads/</a> · <a href='/'>返回</a></p>
<script>
const log=document.getElementById('log');
function line(t){log.textContent+=t+'\n';}
function upOne(file){return new Promise((ok,bad)=>{
  const x=new XMLHttpRequest(); x.open('POST','/upload?name='+encodeURIComponent(file.name));
  const row=document.createElement('div'); log.appendChild(row);
  const t0=Date.now();
  x.upload.onprogress=e=>{if(e.lengthComputable){const mb=e.loaded/1048576,s=(Date.now()-t0)/1000;
    row.textContent=file.name+'  '+(100*e.loaded/e.total).toFixed(1)+'%  '+(mb/Math.max(s,0.1)).toFixed(1)+' MB/s';}};
  x.onload=()=>{if(x.status==200){row.textContent=file.name+'  完成 → '+JSON.parse(x.responseText).saved;ok();}
    else{row.textContent=file.name+'  失败：'+x.status+' '+x.responseText;bad();}};
  x.onerror=()=>{row.textContent=file.name+'  失败：连接断开';bad();};
  x.send(file);});}
document.getElementById('go').onclick=async()=>{const fs=[...document.getElementById('f').files];
  if(!fs.length){line('先选择文件');return;}
  for(const f of fs){try{await upOne(f);}catch(e){}}};
</script></body>"""
    }
}
