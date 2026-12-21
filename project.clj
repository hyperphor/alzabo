(defproject com.hyperphor/alzabo "2.1.1"
  :description "Semantic schema format and tools, for Datomic and other uses."
  :url "http://github.com/hyperphor/alzabo"
  :license {:name "Apache 2 License"
             :url "https://opensource.org/licenses/Apache-2.0"}
  :deploy-repositories [["clojars" {:sign-releases false
                                     :username :env/clojars_username
                                     :password :env/clojars_password}]]
  :dependencies [
                 [com.hyperphor/multitool "0.3.4"]
                 [com.hyperphor/ellum "0.1.6"]
                 [environ "1.2.0"]
                 [camel-snake-kebab "0.4.3"]
                 [inflections "0.15.0"]
                 [hiccup "2.0.0"]
                 [aero "1.1.6"]

                 ;; Clojure
                 [org.clojure/clojure "1.12.5"]
                 [me.raynes/fs "1.4.6"]

                 [hato "1.0.0"]         ;replaces clj-http
                 [cheshire "6.1.0"]    ;necessary for json parse
                 [org.clojure/data.json "2.5.2"]
                 [clj-commons/clj-yaml "1.0.29"]

                 ;; For GraphQL but not used at present
                 #_ [com.walmartlabs/lacinia "1.2.2"]

                 ;; TODO separate out UI into separate project, this should be a smallish library
                 ;; Clojurescript
                 [org.clojure/clojurescript "1.12.42"]
                 [reagent  "0.8.1"]
                 [re-frame "0.10.6"]
                 ]
  :plugins [[lein-cljsbuild "1.1.7"]
            [lein-figwheel  "0.5.16"]]
  :source-paths ["src/cljc" "src/clj" "src/cljs"] 
  :test-paths ["test/cljc" "test/clj" "test/cljs"]
  :aliases {"launch" ["do"
                      ["clean"]
                      ["run" "resources/candel/candel-config.edn" "datomic"]
                      ["run" "resources/candel/candel-config.edn" "documentation"]
                      ["cljsbuild" "once"]
                      ["run" "resources/candel/candel-config.edn" "server" ]
                      ]}
  ;; skip-aot: otherwise the library jar ships compiled copies of every dependency
  :main ^:skip-aot hyperphor.alzabo.core
  :target-path "target/%s"
  :profiles {;; Jena is only needed by import.turtle; provided so library consumers don't inherit it
             :provided {:dependencies [[org.apache.jena/jena-arq "3.16.0"]]}
             :library {:prep-tasks ["compile" ["cljsbuild" "once" "uberjar"]]
                       }
             :uberjar {:aot [hyperphor.alzabo.core]
                       :prep-tasks ["compile" ["cljsbuild" "once" "uberjar"]]
                       :omit-source true}
             :dev {:dependencies [[cider/piggieback "0.3.10"]
                                  [day8.re-frame/re-frame-10x "0.3.3"]
                                  [figwheel-sidecar "0.5.16"]
                                  ]
                   :cljsbuild
                   {:builds {:client {:figwheel     {:on-jsload "hyperphor.alzabo.search.core/run"}
                                      :compiler     {:main "hyperphor.alzabo.search.core"
                                                     :asset-path "js"
                                                     ;; for 10x debugger
                                                     :closure-defines {"re_frame.trace.trace_enabled_QMARK_" true}
                                                     :preloads [day8.re-frame-10x.preload]
                                                     :output-dir "resources/public/js"
                                                     :output-to  "resources/public/js/client.js"

                                                     :optimizations :none
                                                     :source-map true
                                                     :source-map-timestamp true}
                                      :source-paths ["src/clj" "src/cljs" "src/cljc"]
                                      }
                             }}
                   }
             :prod
             {:dependencies [[day8.re-frame/tracing-stubs "0.5.1"]]
              :cljsbuild
              {:builds {:client {
                                 :compiler     {:main "hyperphor.alzabo.search.core"
                                                :asset-path "js"
                                                :closure-defines {goog.DEBUG false}
                                                :output-dir "resources/public/js"
                                                :output-to  "resources/public/js/client.js"
                                                :optimizations :advanced
                                                }
                                 :source-paths ["src/clj" "src/cljs" "src/cljc"]
                                 }
                        }}}
             }

  :clean-targets ^{:protect false} [:target-path
                                    "resources/public/js"
                                    "resources/schema"
                                    "resources/public/schema"]

  :cljsbuild {:builds {:client {:source-paths ["src/clj" "src/cljs" "src/cljc" "env/prod/cljs"]
                                :compiler     {:output-dir "resources/public/js"
                                               :output-to  "resources/public/js/client.js"}}
                       :uberjar {:source-paths ["src/clj" "src/cljs" "src/cljc" "env/prod/cljs"]
                                 :compiler     {:output-dir "resources/public/jsu"
                                                :output-to  "resources/public/jsu/client.js"
                                                :optimizations :advanced
                                                }}}} 

  :figwheel {
             :server-port 3452
             ;; Start an nREPL server into the running figwheel process
             :nrepl-port 7888
             }
  :resource-paths ["resources" "target/cljsbuild"]

  )
