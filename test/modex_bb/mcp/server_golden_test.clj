(ns modex-bb.mcp.server-golden-test
  "Golden wire shapes of the JSON-RPC messages modex-bb answers: initialize,
   ping, tools/list, tools/call (result, tool error, protocol error) and the
   JSON-RPC errors. Runs under Babashka (bb test:bb) and the JVM (clojure -M:test)."
  (:require [clojure.test :refer [deftest is testing]]
            [modex-bb.mcp.protocols :as mcp]
            [modex-bb.mcp.server :as server]
            [modex-bb.mcp.tools :as tools]))

(tools/deftools golden-tools
  (echo "Echo a message"
        [{:keys [msg]
          :type {msg :string}
          :doc  {msg "The message"}}]
        [msg])
  (add "Add two numbers"
       [{:keys [a b]
         :type {a :number b :number}
         :or   {b 1}}]
       [(+ a b)])
  (boom "Always fails"
        [{:keys [] :as _}]
        (throw (ex-info "kaboom" {}))))

(def golden-server
  (server/->server {:name    "golden"
                    :version "1.2.3"
                    :tools   golden-tools}))

(defn- answer [server request]
  (server/handle-message server (merge {:jsonrpc "2.0"} request) (fn [_])))

(deftest initialize-golden
  (testing "a client asking for the server's version gets it"
    (is (= {:jsonrpc "2.0"
            :id      1
            :result  {:protocolVersion "2024-11-05"
                      :capabilities    {:tools     {:listChanged true}
                                        :resources {:listChanged false}
                                        :prompts   {:listChanged false}}
                      :serverInfo      {:name "golden" :version "1.2.3"}}}
           (answer golden-server {:id 1 :method "initialize"
                                  :params {:protocolVersion "2024-11-05"
                                           :capabilities {}
                                           :clientInfo {:name "c" :version "0"}}}))))
  (testing "a client asking for an unknown version gets the server's version"
    (is (= "2024-11-05"
           (get-in (answer golden-server {:id 2 :method "initialize"
                                          :params {:protocolVersion "1999-01-01"}})
                   [:result :protocolVersion]))))
  (testing "a client asking for another revision the server can speak"
    (is (= "2024-11-05"
           (get-in (answer golden-server {:id 3 :method "initialize"
                                          :params {:protocolVersion "2025-06-18"}})
                   [:result :protocolVersion])))))

(deftest ping-golden
  (is (= {:jsonrpc "2.0" :id 7 :result {}}
         (answer golden-server {:id 7 :method "ping"}))))

(deftest tools-list-golden
  (is (= {:jsonrpc "2.0"
          :id      2
          :result  {:tools [{:name        :echo
                             :description "Echo a message"
                             :inputSchema {:type       "object"
                                           :required   [:msg]
                                           :properties {:msg {:type :string :description "The message"}}}}
                            {:name        :add
                             :description "Add two numbers"
                             :inputSchema {:type       "object"
                                           :required   [:a]
                                           :properties {:a {:type :number :description "a"}
                                                        :b {:type :number :description "b"}}}}
                            {:name        :boom
                             :description "Always fails"
                             :inputSchema {:type "object" :required [] :properties {}}}]}}
         (answer golden-server {:id 2 :method "tools/list"}))))

(deftest tools-call-result-golden
  (is (= {:jsonrpc "2.0"
          :id      3
          :result  {:content [{:type "text" :text "hi"}]}}
         (answer golden-server {:id 3 :method "tools/call"
                                :params {:name "echo" :arguments {:msg "hi"}}})))
  (is (= {:jsonrpc "2.0"
          :id      4
          :result  {:content [{:type "text" :text "3"}]}}
         (answer golden-server {:id 4 :method "tools/call"
                                :params {:name "add" :arguments {:a 2}}}))))

(deftest tools-call-tool-error-golden
  (testing "a handler that throws is a tool error, not a protocol error"
    (is (= {:jsonrpc "2.0"
            :id      5
            :result  {:content [{:type "text" :text "kaboom"}]
                      :isError true}}
           (answer golden-server {:id 5 :method "tools/call"
                                  :params {:name "boom" :arguments {}}}))))
  (testing "a wrong argument type is a tool error"
    (is (= {:jsonrpc "2.0"
            :id      6
            :result  {:content [{:type "text"
                                 :text (str [:type-validation-errors
                                             [{:parameter :a :expected :number :got (type "x")}]])}]
                      :isError true}}
           (answer golden-server {:id 6 :method "tools/call"
                                  :params {:name "add" :arguments {:a "x"}}})))))

(deftest tools-call-protocol-error-golden
  (testing "unknown tool"
    (is (= {:jsonrpc "2.0"
            :id      8
            :error   {:code -32602 :message "Unknown tool: nope"}}
           (answer golden-server {:id 8 :method "tools/call"
                                  :params {:name "nope" :arguments {}}}))))
  (testing "missing required argument"
    (is (= {:jsonrpc "2.0"
            :id      9
            :error   {:code -32602 :message "Missing tool parameters: :msg"}}
           (answer golden-server {:id 9 :method "tools/call"
                                  :params {:name "echo" :arguments {}}}))))
  (testing "a server whose call-tool throws without a code"
    (let [bare (reify mcp/AServer
                 (call-tool [_ _ _] (throw (ex-info "no code here" {}))))]
      (is (= {:jsonrpc "2.0"
              :id      10
              :error   {:code -32603 :message "no code here"}}
             (server/handle-tool-call-request bare {:id 10 :params {:name "x" :arguments {}}}))))))

(deftest jsonrpc-errors-golden
  (testing "unknown method"
    (is (= {:jsonrpc "2.0"
            :id      11
            :error   {:code -32601 :message "Method not found: no/such"}}
           (answer golden-server {:id 11 :method "no/such"}))))
  (testing "a line that is not JSON is answered with a parse error and id null"
    (let [message (with-in-str "{not json\n" (server/read-json-rpc-message))]
      (is (= {:jsonrpc "2.0"
              :id      nil
              :error   {:code -32700 :message "Parse error"}}
             (server/handle-message golden-server message (fn [_]))))))
  (testing "notifications are not answered"
    (is (nil? (answer golden-server {:method "notifications/initialized"}))))
  (testing "the initialized notification the server sends"
    (let [sent (promise)
          srv  (server/->server {:name "n" :version "0" :tools {}
                                 :enqueue-notification (fn [m] (deliver sent m))})]
      (server/handle-message srv {:jsonrpc "2.0" :id 12 :method "initialize" :params {}} (fn [_]))
      (is (= {:jsonrpc "2.0" :method "notifications/initialized"}
             (deref sent 1000 :timeout))))))
