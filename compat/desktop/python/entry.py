# GPL-3.0; FongMi/TV sources and desktop adaptations are listed in NOTICE-FongMi-TV.txt.
import base64
import json
import os
import sys
import threading
import traceback
import uuid

# -I keeps user site-packages and PYTHONPATH out of the sidecar process.
sys.path.insert(0, os.path.dirname(os.path.realpath(__file__)))

import app
from runtime.net import proxy_stream
from py4j.java_gateway import CallbackServerParameters, GatewayParameters, JavaGateway, JavaObject, is_instance_of


_METHODS = {
    "homeContent", "homeVideoContent", "categoryContent", "detailContent",
    "searchContent", "playerContent", "isVideoFormat", "manualVideoCheck",
    "liveContent", "action",
}
_JSON_ARGUMENT = {"categoryContent": 3, "detailContent": 0, "playerContent": 2}


class SpiderCallback:
    def __init__(self, gateway, entry, config):
        self.gateway = gateway
        self.entry = entry
        self.config = config
        self.ru = None
        self.stops = {}
        self.lock = threading.RLock()
        self.destroyed = False

    def load(self):
        self.ru = app.spider(
            self.config["cache"], self.config["api"], self.config["siteKey"],
            self.entry.net(), self.entry, self.gateway, self.config["runtimeRoot"],
        )

    def invoke(self, method, args_json):
        args = json.loads(args_json)
        if not isinstance(args, list):
            raise TypeError("Python bridge arguments must be a JSON array")
        if method == "init":
            app.bindNet(
                self.ru, self.entry.net(), self.entry, self.entry.local(),
                self.entry.streams(), self.entry.js(), self.gateway, self.config["runtimeRoot"],
            )
            value = app.init(self.ru, *args)
        else:
            if method not in _METHODS:
                raise AttributeError("Unsupported Python spider method: " + str(method))
            index = _JSON_ARGUMENT.get(method)
            if index is not None:
                args[index] = json.dumps(args[index], ensure_ascii=False, separators=(",", ":"), allow_nan=False)
            value = getattr(app, method)(self.ru, *args)
        if value is None:
            return ""
        return value if isinstance(value, str) else json.dumps(
            value, ensure_ascii=False, separators=(",", ":"), allow_nan=False
        )

    def proxy(self, params_json):
        value = app.proxy(self.ru, params_json)
        if not isinstance(value, (list, tuple)) or len(value) < 3:
            raise ValueError("Python proxy response requires status, MIME and body")
        status, mime, body = value[:3]
        try:
            if isinstance(status, bool) or not isinstance(status, int) or not 100 <= status <= 599:
                raise ValueError("Python proxy status must be an HTTP status code")
            if not isinstance(mime, str):
                raise TypeError("Python proxy MIME must be text")
            headers = value[3] if len(value) > 3 else None
            if headers is not None:
                if not isinstance(headers, dict) or any(not isinstance(key, str) for key in headers):
                    raise TypeError("Python proxy headers must be a string map")
                if any(not isinstance(item, str) for item in headers.values()):
                    raise TypeError("Python proxy headers require single string values")
                headers = json.dumps(headers, ensure_ascii=False, separators=(",", ":"), allow_nan=False)
            if isinstance(body, (bytearray, memoryview)):
                body = bytes(body)
            elif isinstance(body, (str, bytes)):
                pass
            elif isinstance(body, JavaObject):
                if not is_instance_of(self.gateway, body, "java.io.InputStream"):
                    raise TypeError("Python proxy Java body must be an InputStream")
            else:
                body = proxy_stream(body)
        except BaseException as error:
            try:
                if isinstance(body, JavaObject):
                    if is_instance_of(self.gateway, body, "java.io.Closeable"):
                        body.close()
                else:
                    close = getattr(body, "close", None)
                    if callable(close):
                        close()
            except BaseException as closing:
                app.cleanup_failure(error, closing)
            app.raise_failure(error)
        return self.entry.proxyResult(status, mime, body, headers)

    def startDanmaku(self, item_id, emitter):
        stop = app.danmaku(self.ru, item_id, emitter)
        handle = uuid.uuid4().hex
        with self.lock:
            self.stops[handle] = stop
        return handle

    def stopDanmaku(self, handle):
        with self.lock:
            stop = self.stops.pop(handle, None)
        if stop is not None:
            app.sync_result(stop())

    def _stop_danmaku(self):
        failure = None
        with self.lock:
            stops = list(self.stops.values())
            self.stops.clear()
        for stop in stops:
            try:
                app.sync_result(stop())
            except BaseException as error:
                failure = app.cleanup_failure(failure, error)
        return failure

    def closeHelpers(self):
        if self.ru is not None:
            app.close_dialog(self.ru)

    def release(self):
        if self.ru is not None:
            app.release(self.ru, self._stop_danmaku())

    def destroy(self):
        if self.destroyed:
            return
        self.destroyed = True
        failure = self._stop_danmaku()
        if self.ru is not None:
            try:
                app.destroy(self.ru)
            except BaseException as error:
                failure = app.cleanup_failure(failure, error)
        if failure is not None:
            app.raise_failure(failure)

    class Java:
        implements = ["io.legado.desktop.help.tvbox.PythonBridge"]


_STOP = threading.Event()


def _watch_parent():
    sys.stdin.read(1)
    _STOP.set()


def main():
    bootstrap = json.loads(sys.stdin.readline())
    port, token = bootstrap["port"], bootstrap["token"]
    runtime_root = base64.b64decode(bootstrap["rootUtf8"], validate=True).decode("utf-8")
    if type(port) is not int or not 1 <= port <= 65535 or not isinstance(token, str) or not token:
        raise ValueError("Invalid Py4J bootstrap configuration")
    threading.Thread(target=_watch_parent, name="python-host-lifetime", daemon=True).start()
    gateway = JavaGateway(
        gateway_parameters=GatewayParameters(
            address="127.0.0.1", port=port, auth_token=token, eager_load=True,
        ),
        callback_server_parameters=CallbackServerParameters(
            address="127.0.0.1", port=0, auth_token=token,
            daemonize=True, daemonize_connections=True, propagate_java_exceptions=True,
        ),
    )
    runtime = None
    entry = None
    try:
        entry = gateway.entry_point
        config = json.loads(entry.configJson())
        if config["runtimeRoot"] != runtime_root:
            raise RuntimeError("Python runtime root differs from validated bootstrap root")
        callback_port = gateway.get_callback_server().get_listening_port()
        entry.configureCallback(callback_port)
        runtime = SpiderCallback(gateway, entry, config)
        runtime.load()
        entry.register(runtime)
        # Parent closes stdin only after callback release/destroy has returned.
        _STOP.wait()
    except BaseException:
        failure = traceback.format_exc()
        print(failure, file=sys.stderr, flush=True)
        if entry is not None:
            entry.failed(failure)
        raise
    finally:
        failure = None
        try:
            if runtime is not None:
                runtime.release()
        except BaseException as error:
            failure = error
        try:
            gateway.close(close_callback_server_connections=True)
        except BaseException as error:
            failure = app.cleanup_failure(failure, error)
        if failure is not None:
            app.raise_failure(failure)


if __name__ == "__main__":
    main()
