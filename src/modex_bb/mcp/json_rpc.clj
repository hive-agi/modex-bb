(ns modex-bb.mcp.json-rpc
  "JSON-RPC 2.0 envelopes, built by propolis.core.jsonrpc."
  (:require [propolis.core.jsonrpc :as jsonrpc]))

(defn result [id result]
  (jsonrpc/result id result))

(defn error [id error]
  (jsonrpc/error-response id error))

(defn method
  ([id method]
   (jsonrpc/request id method))
  ([method]
   (jsonrpc/notification method)))
