(ns modex-bb.mcp.schema
  "MCP constants. The JSON-RPC version and error codes come from propolis."
  (:require [propolis.core.errors :as errors]
            [propolis.core.jsonrpc :as jsonrpc]))

;;; Constants
(def latest-protocol-version "2024-11-05")
(def json-rpc-version jsonrpc/version)

;; Standard JSON-RPC error codes
(def error-parse (errors/code-of :jsonrpc/parse-error))
(def error-invalid-request (errors/code-of :jsonrpc/invalid-request))
(def error-method-not-found (errors/code-of :jsonrpc/method-not-found))
(def error-invalid-params (errors/code-of :jsonrpc/invalid-params))
(def error-internal (errors/code-of :jsonrpc/internal-error))
