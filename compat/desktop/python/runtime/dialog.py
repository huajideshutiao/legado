import json
from threading import Lock


_CALLBACK_INTERFACE = "com.github.catvod.utils.Dialog$Callback"


def _callback(gateway, callback):
    json_object = gateway.jvm.org.json.JSONObject

    class Callback:
        def onAction(self, event):
            update = callback(json.loads(str(event)))
            if update is None:
                return None
            if not isinstance(update, dict):
                raise TypeError("Dialog action result must be a dict")
            return json_object(json.dumps(update, ensure_ascii=False, allow_nan=False))

        class Java:
            implements = [_CALLBACK_INTERFACE]

    return Callback()


class DialogAdapter:
    def __init__(self, gateway):
        self._gateway = gateway
        self._lock = Lock()
        self._native = None
        self._closed = False

    def __call__(self, options, callback=None):
        if not isinstance(options, dict):
            raise TypeError("Dialog options must be a dict")
        if callback is not None and not callable(callback):
            raise TypeError("Dialog callback must be callable")
        jvm = self._gateway.jvm
        with self._lock:
            if self._closed:
                raise RuntimeError("Dialog owner is closed")
            if self._native is None:
                self._native = self._gateway.entry_point.dialog()
            native = self._native
        json_object = jvm.org.json.JSONObject
        callback = None if callback is None else _callback(self._gateway, callback)
        result = native.show(json_object(json.dumps(options, ensure_ascii=False, allow_nan=False)), callback)
        return None if result is None else json.loads(str(result))

    def close(self):
        with self._lock:
            if self._closed:
                return
            self._closed = True
            native = self._native
        if native is not None:
            native.close()
