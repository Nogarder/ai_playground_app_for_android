package com.aiplayground.host.runtime

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/**
 * Document-start JS SDK injected only into the app's virtual origin. Exposes
 * window.playground (version, env, motion, haptics); all async capability
 * methods go through the origin-scoped native bridge object.
 */
object PlaygroundSdkScript {
    const val BRIDGE_NAME = "__pgNative"

    private const val TEMPLATE = """
(function () {
  'use strict';
  var __envState = __ENV_JSON__;
  var __permissions = __PERMISSIONS_JSON__;
  var __networkAllowed = __NETWORK_ALLOWED__;
  var __sdkVersion = "__SDK_VERSION__";
  var __counter = 0;
  var __pending = {};
  var __envListeners = [];
  var __motionCallbacks = {};
  var __mediaStreams = [];
  var __bridgeAttached = false;

  function __makeError(code, message, hint) {
    var e = new Error(message || code);
    e.name = 'PlaygroundError';
    e.code = code;
    if (hint) { e.hint = hint; }
    return e;
  }

  function __cloneEnv() {
    var copy = JSON.parse(JSON.stringify(__envState));
    if (!copy.sdkVersion) { copy.sdkVersion = __sdkVersion; }
    return copy;
  }

  function __applyCssVars() {
    try {
      var root = document.documentElement;
      if (!root) { return; }
      var area = __envState.safeArea || {};
      root.style.setProperty('--pg-safe-top', (area.top || 0) + 'px');
      root.style.setProperty('--pg-safe-right', (area.right || 0) + 'px');
      root.style.setProperty('--pg-safe-bottom', (area.bottom || 0) + 'px');
      root.style.setProperty('--pg-safe-left', (area.left || 0) + 'px');
    } catch (_) {}
  }

  function __postRaw(payload) {
    try {
      if (window.__pgNative && typeof window.__pgNative.postMessage === 'function') {
        window.__pgNative.postMessage(JSON.stringify(payload));
      }
    } catch (_) {}
  }

  function __attachBridgeListener() {
    if (__bridgeAttached) { return; }
    if (!window.__pgNative || typeof window.__pgNative !== 'object') { return; }
    try {
      window.__pgNative.onmessage = function (event) {
        var msg;
        try { msg = JSON.parse(event.data); } catch (_) { return; }
        if (!msg || typeof msg !== 'object') { return; }
        if (msg.id && __pending[msg.id]) {
          var pending = __pending[msg.id];
          delete __pending[msg.id];
          if (msg.ok) {
            pending.resolve(msg.result);
          } else {
            var er = msg.error || {};
            pending.reject(__makeError(er.code || 'internal_error', er.message || (er.code || 'Native bridge error'), er.hint));
          }
          return;
        }
        if (msg.event === 'envChanged') {
          if (msg.data && typeof msg.data === 'object') { __envState = msg.data; }
          __applyCssVars();
          var snapshot = __cloneEnv();
          var listeners = __envListeners.slice();
          for (var i = 0; i < listeners.length; i++) {
            try { listeners[i](snapshot); } catch (_) {}
          }
          return;
        }
        if (msg.event === 'motion.sample') {
          var sampleData = msg.data || {};
          var callback = __motionCallbacks[sampleData.subscriptionId];
          if (typeof callback === 'function') {
            try { callback(sampleData.sample); } catch (_) {}
          }
          return;
        }
      };
      __bridgeAttached = true;
    } catch (_) {}
  }

  function __call(method, params) {
    return new Promise(function (resolve, reject) {
      __attachBridgeListener();
      if (!window.__pgNative || typeof window.__pgNative.postMessage !== 'function') {
        reject(__makeError('internal_error', 'Native bridge is unavailable'));
        return;
      }
      var id = 'c' + (++__counter);
      __pending[id] = { resolve: resolve, reject: reject };
      try {
        window.__pgNative.postMessage(JSON.stringify({ id: id, method: method, params: params || {} }));
      } catch (_) {
        delete __pending[id];
        reject(__makeError('internal_error', 'Native bridge is unavailable'));
      }
    });
  }

  var __apiEnv = {};
  Object.defineProperties(__apiEnv, {
    viewport: { enumerable: true, get: function () { return __cloneEnv().viewport; } },
    dpr: { enumerable: true, get: function () { return __cloneEnv().dpr; } },
    safeArea: { enumerable: true, get: function () { return __cloneEnv().safeArea; } },
    orientation: { enumerable: true, get: function () { return __cloneEnv().orientation; } },
    colorScheme: { enumerable: true, get: function () { return __cloneEnv().colorScheme; } },
    fontScale: { enumerable: true, get: function () { return __cloneEnv().fontScale; } },
    features: { enumerable: true, get: function () { return __cloneEnv().features; } },
    sdkVersion: { enumerable: true, get: function () { return __cloneEnv().sdkVersion; } },
    onChange: {
      enumerable: true,
      value: function (callback) {
        if (typeof callback !== 'function') { return function () {}; }
        __envListeners.push(callback);
        return function () {
          var index = __envListeners.indexOf(callback);
          if (index >= 0) { __envListeners.splice(index, 1); }
        };
      }
    }
  });

  var __motion = {
    watch: function (callback, options) {
      if (typeof callback !== 'function') {
        return Promise.reject(__makeError('invalid_argument', 'motion.watch requires a callback function'));
      }
      return __call('motion.watch', { options: options || {} }).then(function (result) {
        var subscriptionId = result && result.subscriptionId;
        if (!subscriptionId) {
          throw __makeError('internal_error', 'Native bridge returned no subscription id');
        }
        __motionCallbacks[subscriptionId] = callback;
        return Object.freeze({
          stop: function () {
            if (__motionCallbacks[subscriptionId]) {
              delete __motionCallbacks[subscriptionId];
              __postRaw({ method: 'motion.stop', params: { subscriptionId: subscriptionId } });
            }
          }
        });
      });
    }
  };

  var __haptics = {
    impact: function (kind) {
      return __call('haptics.impact', { kind: kind }).then(function () { return undefined; });
    },
    vibrate: function (ms) {
      return __call('haptics.vibrate', { ms: ms }).then(function () { return undefined; });
    }
  };

  var __location = {
    getCurrent: function (options) {
      if (options !== undefined && (options === null || typeof options !== 'object' || Array.isArray(options))) {
        return Promise.reject(__makeError('invalid_argument', 'location.getCurrent options must be an object'));
      }
      return __call('location.getCurrent', { options: options || {} }).then(function (result) {
        if (!result || typeof result !== 'object') {
          throw __makeError('internal_error', 'Native bridge returned no location');
        }
        return Object.freeze({
          latitude: result.latitude,
          longitude: result.longitude,
          accuracyMeters: result.accuracyMeters,
          timestamp: result.timestamp
        });
      });
    }
  };

  function __stopMediaTracks() {
    var streams = __mediaStreams.slice();
    __mediaStreams = [];
    for (var i = 0; i < streams.length; i++) {
      try {
        streams[i].getTracks().forEach(function (track) { try { track.stop(); } catch (_) {} });
      } catch (_) {}
    }
  }
  try {
    var __mediaDevices = navigator.mediaDevices;
    if (__mediaDevices && typeof __mediaDevices.getUserMedia === 'function') {
      var __originalGetUserMedia = __mediaDevices.getUserMedia.bind(__mediaDevices);
      __mediaDevices.getUserMedia = function (constraints) {
        return __originalGetUserMedia(constraints).then(function (stream) {
          __mediaStreams.push(stream);
          try {
            stream.getTracks().forEach(function (track) {
              track.addEventListener('ended', function () {
                var index = __mediaStreams.indexOf(stream);
                if (index >= 0) { __mediaStreams.splice(index, 1); }
              });
            });
          } catch (_) {}
          return stream;
        });
      };
    }
  } catch (_) {}
  try {
    Object.defineProperty(window, '__pgStopMediaTracks', {
      value: __stopMediaTracks, configurable: false, enumerable: false, writable: false
    });
  } catch (_) {}

  var __api = {};
  Object.defineProperty(__api, 'version', { enumerable: true, value: __sdkVersion });
  Object.defineProperty(__api, 'env', { enumerable: true, value: __apiEnv });
  Object.defineProperty(__api, 'motion', { enumerable: true, value: __motion });
  Object.defineProperty(__api, 'haptics', { enumerable: true, value: __haptics });
  Object.defineProperty(__api, 'location', { enumerable: true, value: __location });

  if (!__networkAllowed) {
    ['WebSocket', 'RTCPeerConnection', 'webkitRTCPeerConnection'].forEach(function (name) {
      try {
        Object.defineProperty(window, name, {
          value: undefined, configurable: false, enumerable: false, writable: false
        });
      } catch (_) {
        try { window[name] = undefined; } catch (__) {}
      }
    });
  }

  try {
    Object.defineProperty(window, 'playground', {
      value: __api, configurable: false, enumerable: true, writable: false
    });
  } catch (_) {}

  window.addEventListener('error', function (event) {
    try {
      var message = event && event.message ? String(event.message) : 'Uncaught error';
      var source = '';
      if (event && event.filename) {
        source = event.filename + ':' + (event.lineno || 0) + ':' + (event.colno || 0);
      }
      var stack = event && event.error && event.error.stack ? String(event.error.stack) : '';
      __postRaw({ method: '__log', params: { type: 'exception', level: 'error', message: message, source: source, stack: stack } });
    } catch (_) {}
  });
  window.addEventListener('unhandledrejection', function (event) {
    try {
      var reason = event ? event.reason : null;
      var message = 'Unhandled promise rejection';
      try {
        if (typeof reason === 'string') { message = reason; }
        else if (reason && reason.message) { message = String(reason.message); }
        else { message = JSON.stringify(reason); }
      } catch (_) { message = String(reason); }
      var stack = reason && reason.stack ? String(reason.stack) : '';
      __postRaw({ method: '__log', params: { type: 'rejection', level: 'error', message: message, stack: stack } });
    } catch (_) {}
  });

  __attachBridgeListener();
  __applyCssVars();
  __postRaw({ method: '__ready', params: {} });
})();
"""

    fun documentStartScript(
        envJson: String,
        permissions: List<String>,
        networkAllowed: Boolean,
        sdkVersion: String,
    ): String {
        val permissionsJson = JsonArray(permissions.map { JsonPrimitive(it) }).toString()
        return TEMPLATE
            .replace("__ENV_JSON__", envJson)
            .replace("__PERMISSIONS_JSON__", permissionsJson)
            .replace("__NETWORK_ALLOWED__", networkAllowed.toString())
            .replace("__SDK_VERSION__", sdkVersion)
    }
}
