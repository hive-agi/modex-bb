(ns modex-bb.mcp.server-propolis-test
  "Version negotiation, and the answers checked against the propolis MCP
   schemas of the agreed revision. Runs under Babashka and the JVM."
  (:require [cheshire.core :as json]
            [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [modex-bb.mcp.server :as server]
            [modex-bb.mcp.server-golden-test :refer [golden-tools]]
            [propolis.core.jsonrpc :as jsonrpc]
            [propolis.mcp.schema :as schema]
            [propolis.mcp.results :as results]))

(def multi-server
  (server/->server {:name              "multi"
                    :version           "0"
                    :protocol-versions ["2025-06-18" "2024-11-05"]
                    :tools             golden-tools}))

(defn- answer
  "The answer as a client decodes it from the wire."
  [server request]
  (some-> (server/handle-message server (merge {:jsonrpc "2.0"} request) (fn [_]))
          json/generate-string
          (json/parse-string true)))

(defn- initialize [server requested]
  (answer server {:id 1 :method "initialize" :params {:protocolVersion requested}}))

(deftest negotiation
  (testing "a revision the server speaks is answered as asked"
    (is (= "2024-11-05" (get-in (initialize multi-server "2024-11-05") [:result :protocolVersion])))
    (is (= "2025-06-18" (get-in (initialize multi-server "2025-06-18") [:result :protocolVersion]))))
  (testing "an unknown revision gets the server's preferred one"
    (is (= "2025-06-18" (get-in (initialize multi-server "1999-01-01") [:result :protocolVersion]))))
  (testing "no requested revision gets the server's preferred one"
    (is (= "2025-06-18" (get-in (answer multi-server {:id 1 :method "initialize"}) [:result :protocolVersion]))))
  (testing "protocol-version stays the first supported revision"
    (is (= ["2025-06-18" "2024-11-05"] (server/supported-versions multi-server)))))

(deftest server-refuses-revision-without-initialize
  (doseq [[label opts] [["an unknown revision" {:protocol-version "1999-01-01"}]
                        ["the modern revision" {:protocol-version "2026-07-28"}]
                        ["an unknown revision in the list" {:protocol-versions ["2025-06-18" "1999-01-01"]}]
                        ["the modern revision in the list" {:protocol-versions ["2026-07-28" "2024-11-05"]}]]]
    (testing label
      (let [refusal (try (server/->server (merge {:name "x" :version "0" :tools {}} opts))
                         nil
                         (catch Exception e e))]
        (is (some? refusal) "->server refuses it instead of answering initialize with result null")
        (is (re-find #"initialize" (str (ex-message refusal))))
        (is (= :modex-bb/unsupported-protocol-version (:cause (ex-data refusal)))))))
  (testing "every legacy revision propolis knows is accepted"
    (doseq [revision ["2024-11-05" "2025-03-26" "2025-06-18" "2025-11-25"]]
      (let [srv (server/->server {:name "x" :version "0" :tools {} :protocol-version revision})]
        (is (= revision (get-in (initialize srv revision) [:result :protocolVersion])))))))

(deftest tool-results-are-shaped-for-the-negotiated-revision
  (doseq [requested ["2024-11-05" "2025-06-18"]]
    (testing requested
      (let [srv    (server/->server {:name              "multi"
                                     :version           "0"
                                     :protocol-versions ["2025-06-18" "2024-11-05"]
                                     :tools             golden-tools})
            shaped (atom [])
            real   results/call-tool-result]
        (initialize srv requested)
        (is (= requested (server/agreed-version srv)))
        (with-redefs [results/call-tool-result (fn [revision & more]
                                                 (swap! shaped conj revision)
                                                 (apply real revision more))]
          (answer srv {:id 3 :method "tools/call" :params {:name "echo" :arguments {:msg "hi"}}})
          (answer srv {:id 4 :method "tools/call" :params {:name "boom" :arguments {}}}))
        (is (seq @shaped))
        (is (= #{requested} (set @shaped)))))))

(defn- valid? [contract revision value]
  (m/validate (schema/schema-for contract revision) value))

(deftest answers-match-propolis-schemas
  (doseq [revision ["2024-11-05" "2025-06-18"]]
    (testing revision
      (let [init (initialize multi-server revision)]
        (is (= :success (jsonrpc/classify init)))
        (is (valid? :initialize-result revision (:result init))))
      (let [listed (answer multi-server {:id 2 :method "tools/list"})]
        (is (= :success (jsonrpc/classify listed)))
        (is (= 3 (count (get-in listed [:result :tools]))))
        (is (every? #(valid? :tool revision %) (get-in listed [:result :tools]))))
      (doseq [[args error?] [[{:name "echo" :arguments {:msg "hi"}} false]
                             [{:name "boom" :arguments {}} true]]]
        (let [called (answer multi-server {:id 3 :method "tools/call" :params args})]
          (is (= :success (jsonrpc/classify called)))
          (is (valid? :call-tool-result revision (:result called)))
          (is (= error? (true? (get-in called [:result :isError])))))))))

(deftest errors-are-jsonrpc-error-responses
  (doseq [request [{:id 4 :method "no/such"}
                   {:id 5 :method "tools/call" :params {:name "nope" :arguments {}}}
                   {:id 6 :method "tools/call" :params {:name "echo" :arguments {}}}]]
    (is (= :error (jsonrpc/classify (answer multi-server request))))))
