#!/usr/bin/env bb
(ns core 
  (:require 
    [cheshire.core :as json]
    [hiccup2.core :as h]
    [org.httpkit.server]
    [ring.middleware.params :refer [wrap-params]]
    [clj-simple-router.core :as router]
    [selmer.parser :refer [render-file]]
    [starfederation.datastar.clojure.api :as d*]
    [starfederation.datastar.clojure.adapter.http-kit2 :as hk]
    [todoapp]))

(comment

  'comment)

;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Config
;;;;;;;;;;;;;;;;;;;;;;;;;;

(def port 3000)

;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Helpers
;;;;;;;;;;;;;;;;;;;;;;;;;;

(def sse-connections (atom #{}))

(defn use-sse [handler]
  (fn [req]
    (hk/->sse-response req
      {hk/on-open
       (fn [sse]
         (swap! sse-connections conj sse)
         (d*/with-open-sse sse
           (handler req sse)))
       hk/on-close
       (fn [sse status]
         (swap! sse-connections disj sse)
         (println status))
       hk/on-exception
       (fn [e]
         (println e))})))

(defn html [h]
  (str (h/html h)))

(defn parse-json [s]
  (json/parse-string s true))

(defn get-signals [req]
  (-> req d*/get-signals parse-json))

;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Handlers
;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn index [req]
  {:status 200
   :body (render-file "index.html" {})})

(defn js [req]
  {:status 200
   :body (render-file "client.cljs" {})})

(def message "Hello from server!")

(defn update-hello [req sse]
  (let [d (-> req get-signals :delay int)]
    (dotimes [i (count message)]
      (d*/patch-elements! sse
        (html [:h1 {:id "message"}
               (subs message 0 (inc i))]))
      (Thread/sleep d))
    (d*/console-log! sse message)))

(import '[java.time LocalTime]
        '[java.time.format DateTimeFormatter])

(def dt-format (DateTimeFormatter/ofPattern "HH:mm:ss"))

(defn now []
  (.format (LocalTime/now) dt-format))

(defn update-clock [req sse]
  (d*/patch-elements! sse
    (html [:h1 {:id "clock"
                :data-on-interval__duration.1s (d*/sse-get "/clock-sse")}
           (now)])))

;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Minecraft tower screenshot
;;;;;;;;;;;;;;;;;;;;;;;;;;

(def tower-image (java.io.File. "../jl/mini_minecraft.png"))

(defn tower-png [req]
  (if (.exists tower-image)
    {:status 200
     :headers {"Content-Type" "image/png"
               "Cache-Control" "no-store"}
     :body (java.nio.file.Files/readAllBytes (.toPath tower-image))}
    {:status 404
     :headers {"Content-Type" "text/plain; charset=utf-8"}
     :body "mini_minecraft.png not found"}))

(defn tower [req]
  {:status 200
   :headers {"Content-Type" "text/html; charset=utf-8"}
   :body (str "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">"
              "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
              "<title>Mini Minecraft Tower</title>"
              "<style>html,body{margin:0;min-height:100%;background:#f1f5fb;color:#162033;"
              "font-family:system-ui,-apple-system,sans-serif}main{max-width:1200px;margin:0 auto;"
              "padding:24px;text-align:center}h1{font-size:1.4rem;font-weight:600;margin:0 0 16px}"
              "img{max-width:100%;height:auto;border-radius:12px;box-shadow:0 18px 50px #25345233}"
              "a{color:#2563eb}</style></head><body><main><h1>Mini Minecraft Tower</h1>"
              "<img src=\"/tower.png?v=" (System/nanoTime) "\" alt=\"Mini Minecraft tower at night\">"
              "<p><a href=\"/tower.png\">Open raw screenshot</a></p></main></body></html>")})

;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Routes
;;;;;;;;;;;;;;;;;;;;;;;;;;
(def routes (merge {"GET /" index
                    "GET /client.cljs" js
                    "GET /hello-sse" (use-sse #'update-hello)
                    "GET /clock-sse" (use-sse #'update-clock)
                    "GET /tower" tower
                    "GET /tower.png" tower-png}
                   todoapp/routes))

;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Server
;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn -main [& args]
  (let [url (str "http://localhost:" port "/")]
    (def srv (org.httpkit.server/run-server
              (-> (router/router routes)
                  (wrap-params)
                  (hk/wrap-start-responding))
              {:port port}))
    (println "serving" url)))

(require '[sci.nrepl.browser-server :as browser])
(require '[babashka.nrepl.server :as nrepl])
(when (= *file* (System/getProperty "babashka.file"))
  (browser/start! {:nrepl-port 3339 :websocket-port 3340})
  (nrepl/start-server! {:host "127.0.0.1" :port 3333})
  ;; (srv)
  (-main)
  @(promise))
