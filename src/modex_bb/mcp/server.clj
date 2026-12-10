(ns modex-bb.mcp.server
  "Handles JSON RPC interface and dispatches to an MCP server.
   Babashka-compatible version using cheshire for JSON. Envelopes, error
   codes, version agreement and results come from propolis."
  (:require [modex-bb.mcp.log :as log]
            [cheshire.core :as json]
            [modex-bb.mcp.protocols :as mcp :refer [AServer ANegotiate]]
            [modex-bb.mcp.schema :as schema]
            [modex-bb.mcp.json-rpc :as json-rpc]
            [modex-bb.mcp.tools :as tools]
            [propolis.core.errors :as errors]
            [propolis.mcp.results :as results]
            [propolis.mcp.revisions :as revisions]))

(defn- text-content [results]
  (vec (for [result results]
         {:type "text"
          :text (str result)})))

(defn format-tool-results
  "Format a tool result into an MCP CallToolResult with text content."
  ([results] (format-tool-results schema/latest-protocol-version results))
  ([revision results]
   (results/call-tool-result revision (text-content results))))

(defn format-tool-errors
  "Format tool errors into an MCP CallToolResult with isError true."
  ([errors] (format-tool-errors schema/latest-protocol-version errors))
  ([revision errors]
   (results/call-tool-result revision (text-content errors) {:error? true})))

(defn supported-versions
  "Revisions `server` speaks, newest first."
  [server]
  (if (satisfies? ANegotiate server)
    (mcp/supported-protocol-versions server)
    [(mcp/protocol-version server)]))

(defn negotiate-version
  "The revision answered to an initialize asking for `requested`: the
   requested one when the server speaks it, otherwise the server's own."
  [server requested]
  (let [agreed (revisions/negotiate (supported-versions server) :initialize requested)]
    (if (errors/error? agreed)
      (mcp/protocol-version server)
      agreed)))

(defn agreed-version
  "The revision `server` agreed at its last initialize; its own
   protocol-version before an initialize, or for a server that does not
   negotiate."
  [server]
  (or (when (satisfies? ANegotiate server)
        (mcp/agreed-protocol-version server))
      (mcp/protocol-version server)))

(defn- agree!
  "Keep `revision` as the agreed one when `server` negotiates; returns it."
  [server revision]
  (when (satisfies? ANegotiate server)
    (mcp/agree-protocol-version! server revision))
  revision)

(defn- check-revisions!
  "Throws unless every revision is one propolis agrees by the initialize
   handshake (a :legacy revision). An unknown revision, or the modern
   2026-07-28 (no initialize), would answer initialize with result null."
  [revisions]
  (when-let [refused (seq (remove #(= :legacy (revisions/era %)) revisions))]
    (throw (ex-info (str "Unsupported MCP protocol revision " (pr-str (vec refused))
                         ": a modex-bb server speaks only revisions agreed by initialize "
                         (pr-str (filterv #(= :legacy (revisions/era %)) revisions/ordered)))
                    {:cause     :modex-bb/unsupported-protocol-version
                     :refused   (vec refused)
                     :supported (filterv #(= :legacy (revisions/era %)) revisions/ordered)})))
  revisions)

(defn ->server
  "Returns a reified instance of AServer (an MCP Server),
  given tools, resources and prompts. Only tools are supported at this time.
  :protocol-versions lists the revisions it speaks, newest first; the first
  is its protocol-version. Every revision must be one agreed by initialize.
  The server keeps the revision its last initialize agreed."
  [{:keys [protocol-version protocol-versions
           name version initialize
           tools resources prompts
           on-receive
           on-send
           enqueue-notification]
    :or   {initialize (fn [_init-params])}}]
  (let [protocol-versions (vec (or (seq protocol-versions)
                                   [(or protocol-version schema/latest-protocol-version)]))
        protocol-version  (or protocol-version (first protocol-versions))
        agreed            (atom nil)]
    (check-revisions! (distinct (cons protocol-version protocol-versions)))
    (reify
      ANegotiate
      (supported-protocol-versions [_this] protocol-versions)
      (agreed-protocol-version [_this] @agreed)
      (agree-protocol-version! [_this revision] (reset! agreed revision))

      AServer
      (protocol-version [_this] protocol-version)

      (server-name [_this] name)
      (version [_this] version)

      (capabilities [_this]
        {:tools     {:listChanged (boolean (seq tools))}
         :resources {:listChanged (boolean (seq resources))}
         :prompts   {:listChanged (boolean (seq prompts))}})

      (on-receive [_this msg]
        (when on-receive (on-receive msg)))

      (on-send [_this msg]
        (when on-send (on-send msg)))

      (enqueue-notification [_this msg]
        (when enqueue-notification
          (enqueue-notification msg)))

      (initialize [_this init-params]
        (initialize init-params))

      (list-tools [_this]
        (->> (vals tools)
             (mapv tools/tool->json-schema)))

      (list-resources [_this] [])
      (list-prompts [_this] [])

      (call-tool
        [_this tool-name arg-map]
        (let [tool-key (keyword tool-name)
              tool     (if tool-key (get tools tool-key))]
          (if-not tool
            (throw (ex-info (str "Unknown tool: " (str tool-name))
                            {:code      schema/error-invalid-params
                             :cause     :tool.exception/missing-tool
                             :tool/name tool-name}))
            (tools/invoke-tool tool arg-map)))))))

(defn read-json-rpc-message
  "Reads a JSON value from stdin and coerces map string keys to keywords.
  Returns parse error on JSON parse exception."
  []
  (try
    (when-let [line (read-line)]
      (log/debug "Received message:" line)
      (json/parse-string line true))  ; true = keyword keys
    (catch Exception e
      (log/debug "Error parsing message:" (ex-message e))
      (with-meta {:error (errors/->error-object (errors/error :jsonrpc/parse-error))}
        {::parse-error true}))))

(defn write-json-rpc!
  "Writes JSON to stdout with locking for thread safety.
  Returns string written on success, nil otherwise."
  [message]
  (try
    (let [json-str (json/generate-string message)]
      (log/debug "Server Sending message:" json-str)
      (locking *out*
        (println json-str)
        (flush))
      json-str)
    (catch Exception e
      (log/debug "Error writing message:" (ex-message e))
      nil)))

(defn- error-code
  "The JSON-RPC code an exception carries in its ex-data, or internal error."
  [err-data]
  (let [code (:code err-data)]
    (if (int? code) code schema/error-internal)))

(defn handle-tool-call-request
  "Handles tools/call request and invokes tool. Returns JSON-RPC result or error."
  [server {:as _request :keys [id params]}]
  (log/debug "Handling tools/call request (ID " id ") with params:" (pr-str params))
  (let [{tool-name :name
         arg-map   :arguments} params]
    (try
      (let [{:keys [success results errors]} (mcp/call-tool server tool-name arg-map)
            revision (agreed-version server)]
        (if success
          (->> (format-tool-results revision results)
               (json-rpc/result id))
          (do
            (log/debug "Tool Error:" errors)
            (->> (format-tool-errors revision errors)
                 (json-rpc/result id)))))
      (catch Exception ex
        (log/debug "handle-tool-call-request exception:" ex)
        (json-rpc/error id {:code    (error-code (ex-data ex))
                            :message (str (ex-message ex))})))))

(defn handle-request
  "Router for AServer - dispatches to appropriate handler based on method."
  [mcp-server, {:as request :keys [id method params]} & [send-notification]]
  (try
    (case method
      "ping" (do
               (log/debug "Handling ping request with id:" id)
               (json-rpc/result id {}))

      "tools/call" (handle-tool-call-request mcp-server request)

      "initialize" (let [revision      (agree! mcp-server (negotiate-version mcp-server (:protocolVersion params)))
                         init-response (results/initialize-result
                                        revision
                                        (mcp/capabilities mcp-server)
                                        {:name    (mcp/server-name mcp-server)
                                         :version (mcp/version mcp-server)})]
                     (let [inited-notification (json-rpc/method "notifications/initialized")]
                       (mcp/enqueue-notification mcp-server inited-notification)
                       (future
                         (log/warn 'initialize)
                         (try
                           (mcp/initialize mcp-server params)
                           (send-notification inited-notification)
                           (catch Exception ex
                             (log/error "MCP Server initialize failed:" (ex-message ex))))))

                     (json-rpc/result id init-response))

      "tools/list" (json-rpc/result id {:tools (mcp/list-tools mcp-server)})
      "prompts/list" (do
                       (log/debug "Handling prompts/list request with id:" id)
                       (json-rpc/result id {:prompts (mcp/list-prompts mcp-server)}))
      "resources/list" (do
                         (log/debug "Handling resources/list request with id:" id)
                         (json-rpc/result id {:resources (mcp/list-resources mcp-server)}))
      (do
        (log/debug "Unknown method:" method)
        (json-rpc/error id {:code    schema/error-method-not-found
                            :message (str "Method not found: " method)})))
    (catch Exception e
      (log/error "Error handling request:" (ex-message e))
      (json-rpc/error id {:code    schema/error-internal
                          :message (str "Internal error: " (ex-message e))}))))

(defn notification?
  "Notifications have method, but no id."
  [{:as _message :keys [method id]}]
  (and method (not id)))

(defn handle-notification
  "We don't need to do anything special for notifications right now."
  [{:as _notification :keys [method]}]
  (log/debug "Received notification:" method)
  nil)

(defn handle-message
  "Returns a JSON-RPC message."
  [server message send-notification]
  (try
    (log/debug "Handling message:" message)
    (cond
      (::parse-error (meta message))
      (do (log/debug "Parse error, answering with id null")
          (json-rpc/error nil (:error message)))

      (:error message)
      (log/debug "Error message:" message)

      (and (:method message) (:id message))
      (handle-request server message send-notification)

      (notification? message)
      (do
        (log/debug "Handling notification:" (:method message))
        (handle-notification message))

      :else
      (do (log/warn "Unknown message type:" message)
          nil))
    (catch Exception e
      (log/error "Critical error handling message:" (ex-message e))
      (if-let [id (:id message)]
        (json-rpc/error id {:code    schema/error-internal
                            :message (str "Internal error: " (ex-message e))})
        nil))))

(defn start-server!
  "Main server loop - reads from stdin, writes to stdout."
  [server]
  (log/debug "Starting Modex MCP server (Babashka)...")
  (try
    (let [send-notification-handler (fn [message] (write-json-rpc! message))]
      (loop []
        (log/debug "Waiting for request...")
        (let [message (read-json-rpc-message)]
          (mcp/on-receive server message)

          (if-not message
            (log/debug "Reader returned nil, client probably disconnected")

            (do (future
                  (let [?response (handle-message server message send-notification-handler)]
                    (when ?response
                      (log/debug "Responding with messages:" (pr-str ?response))
                      (mcp/on-send server ?response)
                      (write-json-rpc! ?response))))
                (recur))))))

    (log/debug "Exiting.")
    (catch Exception e
      (log/error "Critical error in server:" (ex-message e)))))
