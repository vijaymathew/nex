(ns nex.types.concurrency
  "Tasks and channels at the value level: the record representations and the
   blocking/async operations on them, shared by the interpreter and the
   compiled backends. Extracted from nex.interpreter (backend-alignment
   Stage D); scheduling (spawn) stays with each engine."
  (:require [nex.types.runtime :as rt])
  (:import [java.util.concurrent CompletableFuture ExecutionException ExecutorService Executors
            ThreadFactory TimeUnit TimeoutException CancellationException]
           [java.util.concurrent.atomic AtomicLong AtomicReference]))

(def nex-array-from rt/nex-array-from)

(def channel-closed-signal ::channel-closed)

(def channel-timeout-signal ::channel-timeout)

(def task-timeout-signal ::task-timeout)

(defn current-time-ms []
  (System/currentTimeMillis))

(defn timeout-ms
  [v]
  (let [n (cond
            (integer? v) v
            (number? v) (long v)
            :else nil)]
    (when (or (nil? n) (neg? n))
      (throw (ex-info "Timeout must be a non-negative Integer" {:timeout v})))
    n))

(defn queue-empty [] clojure.lang.PersistentQueue/EMPTY)

(defn queue-conj [q x]
  (conj (or q (queue-empty)) x))

(defn queue-pop [q]
  [(peek q) (pop q)])

(defn- daemon-thread-pool
  "Unbounded pool of daemon threads, so tasks still running when the program
   ends don't keep the JVM alive."
  ^ExecutorService []
  (let [n (AtomicLong.)]
    (Executors/newCachedThreadPool
     (reify ThreadFactory
       (newThread [_ r]
         (doto (Thread. ^Runnable r (str "nex-task-" (.incrementAndGet n)))
           (.setDaemon true)))))))

(defn- virtual-thread-executor
  "One virtual thread per task (Java 21+), or nil on an older JVM. Looked up
   reflectively because Nex still runs on Java 17."
  ^ExecutorService []
  (try
    (.invoke (.getMethod Executors "newVirtualThreadPerTaskExecutor" (make-array Class 0))
             nil (object-array 0))
    (catch Exception _ nil)))

(defonce ^{:doc "Executor that runs spawned tasks. Tasks often block (channels, sleep, IO),
   so they must not share the JVM's common pool: it has about one thread per
   core, and a few blocked tasks there stall every other task."}
  task-executor
  (delay (or (virtual-thread-executor) (daemon-thread-pool))))

;;
;; Failures nothing awaited
;;
;; A task's failure reaches the program only through `await` (or `select`,
;; `await_any`, `await_all`). A failed task that nothing awaits would otherwise
;; vanish without a trace, so the program that runs Nex code (`nex file.nex`,
;; a compiled jar) asks for them to be kept, and reports those still unawaited
;; when the program ends (Definition, Section 6.1).

(defonce ^:private ^java.util.concurrent.ConcurrentHashMap unawaited-failures
  ;; task future -> [order failure]: a CompletableFuture hashes by identity.
  (java.util.concurrent.ConcurrentHashMap.))

(defonce ^:private failure-order (AtomicLong.))

(defonce ^:private failure-reports
  ;; {:owner <who reports> :report <fn of the failures>}, or nil while no
  ;; program has asked for reports: then nothing is kept (the test suite, the
  ;; REPL, an embedding host).
  (atom nil))

(defn take-unawaited-failures!
  "The failures, in the order they happened, of tasks that failed and have
   not been awaited since; they are forgotten, so each is taken once."
  []
  (let [entries (vec (.entrySet unawaited-failures))]
    (->> entries
         (keep (fn [^java.util.Map$Entry entry]
                 ;; remove, not clear: a task awaited meanwhile is gone already
                 (when (.remove unawaited-failures (.getKey entry) (.getValue entry))
                   (.getValue entry))))
         (sort-by first)
         (mapv second))))

(defn report-unawaited-failures!
  "Ask for the failures of tasks nothing awaits to be kept, and for REPORT (a
   function of a non-empty vector of throwables) to print them. OWNER names the
   caller. The first caller wins: a later call, such as a compiled program's
   own launcher run inside `nex file.nex`, changes nothing. Whatever is still
   unreported when the JVM shuts down (`exit`, an interrupt, a program that
   failed) is reported then. Returns the owner in charge."
  [owner report]
  (let [[old new] (swap-vals! failure-reports #(or % {:owner owner :report report}))]
    (when (nil? old)
      (.addShutdownHook (Runtime/getRuntime)
                        (Thread. ^Runnable
                         (fn []
                           (let [failures (take-unawaited-failures!)]
                             (when (seq failures)
                               ((:report new) failures)
                               (flush)))))))
    (:owner new)))

(def ^:dynamic *hosted-loader*
  "The loader of a compiled program that `nex FILE` runs in this JVM, or nil
   for one run from its jar, whose classes this runtime's own loader finds.
   A builtin that makes an object of the program's, such as an
   Http_Response, looks its class up there. In a source checkout the
   runtime's loader happens to find it too, in Clojure's class cache; in a
   release, compiled ahead of time, it does not."
  nil)

(def ^:dynamic *hosted-launch*
  "True while a host runs a compiled program's launcher in its own JVM
   (nex.eval/run-compiled), rather than the launcher starting the JVM itself
   (`java -jar`). The launcher then leaves failures nothing awaited to the
   host: it must not keep them, nor exit the host's JVM over them."
  false)

(defn unawaited-failures-owner
  "Who asked for failures nothing awaited to be reported, or nil."
  []
  (:owner @failure-reports))

(defn- note-failure!
  "Keep FAILURE of the task whose future is CF, for reporting unless the task
   is awaited. Called before CF completes, so an await that sees the failure
   always finds it here to remove."
  [cf failure]
  (when @failure-reports
    (.put unawaited-failures cf [(.incrementAndGet ^AtomicLong failure-order) failure])))

(defn note-awaited!
  "The outcome of the task with future CF has reached the program, so its
   failure, if it failed, is not to be reported as unawaited."
  [cf]
  (.remove unawaited-failures cf))

(defn make-task
  ([future] (make-task future nil))
  ([future runner]
   {:nex-builtin-type :Task
    :future future
    :runner runner}))

(defn spawn-task
  "A Task running F (a no-arg fn) on EXECUTOR (the task executor by default).
   Unlike CompletableFuture/supplyAsync, it records the thread running F in
   the task's :runner, so task-cancel can interrupt it: cancelling a
   supplyAsync future only marks it cancelled and leaves its body running."
  ([f] (spawn-task f @task-executor))
  ([f ^java.util.concurrent.Executor executor]
   (let [cf (CompletableFuture.)
         runner (AtomicReference.)]
     (.execute executor
               (fn []
                 (locking runner (.set runner (Thread/currentThread)))
                 (try
                   ;; Cancelled before it started: don't run it at all.
                   (when-not (.isDone cf)
                     (try
                       (.complete cf (f))
                       (catch Throwable e
                         (note-failure! cf e)
                         ;; Already done means cancelled: not a failure.
                         (when-not (.completeExceptionally cf e)
                           (note-awaited! cf)))))
                   (finally
                     ;; Once cleared, task-cancel can no longer interrupt this
                     ;; thread; drop an interrupt that landed before that, so
                     ;; it doesn't leak into whatever the pool runs next.
                     (locking runner (.set runner nil))
                     (Thread/interrupted)))))
     (make-task cf runner))))

;; Promise helpers for the cljs Task/await machinery (make-task, await-all-tasks).

(defn make-channel
  ([] (make-channel 0))
  ([capacity]
   {:nex-builtin-type :Channel
    :lock (Object.)
    :state (atom {:closed? false
                  :capacity capacity
                  :buffer (queue-empty)
                  :senders (queue-empty)
                  :receivers (queue-empty)})}))

(defn task-await
  "TASK's result, waiting at most TIMEOUT ms when one is given
   (task-timeout-signal if it is not done by then). A failed task's failure is
   raised here, and no longer counts as unawaited."
  ([task]
   (task-await task nil))
  ([task timeout]
   (try
     (if (nil? timeout)
       (.get ^CompletableFuture (:future task))
       (.get ^CompletableFuture (:future task) (timeout-ms timeout) TimeUnit/MILLISECONDS))
     (catch TimeoutException _ task-timeout-signal)
     (catch CancellationException _
       (throw (ex-info "Task cancelled" {:task task})))
     (catch ExecutionException e
       (note-awaited! (:future task))
       (throw (or (.getCause e) e)))
     (catch InterruptedException e
       (.interrupt (Thread/currentThread))
       (throw e)))))

(defn task-done? [task]
  (.isDone ^CompletableFuture (:future task)))

(defn await-all-tasks
  [tasks]
  (nex-array-from (map task-await tasks)))

(defn await-any-task
  [tasks]
  (when (empty? tasks)
    (throw (ex-info "await_any requires at least one task" {})))
  (loop []
    (if-let [ready-task (some #(when (task-done? %) %) tasks)]
      (task-await ready-task)
      (do
        (Thread/sleep 1)
        (recur)))))

(defn task-cancel
  "Cancel TASK, interrupting its thread if it is running (so a task blocked
   in sleep, await or a channel operation stops there). True if TASK is now
   cancelled (including by an earlier call); false if it had already
   finished."
  [task]
  (let [^CompletableFuture cf (:future task)
        was-done? (.isDone cf)
        cancelled? (.cancel cf true)]
    (when (and cancelled? (not was-done?))
      (when-let [^AtomicReference runner (:runner task)]
        (locking runner
          (when-let [^Thread t (.get runner)]
            (.interrupt t)))))
    cancelled?))

(defn task-cancelled? [task]
  (.isCancelled ^CompletableFuture (:future task)))

;;
;; Running alone
;;
;; `nex check` calls a routine on a thread of its own, with no other task
;; that could ever send to or receive from the channels it passes. A channel
;; operation that would wait there would wait for ever, so it is decided at
;; once: a timed one gives its timeout result, and an untimed one raises
;; would-wait-alone, which the checker counts as an input it cannot test.

(defonce ^:private ^ThreadLocal alone (ThreadLocal.))

(defn call-alone
  "Call F, a function of no arguments, with this thread's channel operations
   decided at once rather than waiting (see above)."
  [f]
  (let [before (.get alone)]
    (.set alone true)
    (try (f)
         (finally (.set alone before)))))

(defn- alone? [] (true? (.get alone)))

(defn would-wait-alone?
  "Whether throwable T says a channel operation would have waited for ever
   (see call-alone)."
  [t]
  (true? (:nex/would-wait-alone (ex-data t))))

(defn- would-wait-alone [operation]
  (ex-info (str "The channel " operation " would wait for ever: no other task can use the channel")
           {:nex/would-wait-alone true}))

(defn queue-remove-first
  [q pred]
  (reduce (fn [acc item]
            (let [{:keys [removed out]} acc]
              (if (and (not removed) (pred item))
                {:removed true :out out}
                {:removed removed :out (queue-conj out item)})))
          {:removed false :out (queue-empty)}
          q))

(defn channel-send
  ([ch value]
   (channel-send ch value nil))
  ([ch value timeout]
   (let [ack (promise)
         timed? (some? timeout)
         deliver-now
         (locking (:lock ch)
           (let [{:keys [closed? receivers capacity buffer]} @(:state ch)]
             (when closed?
               (throw (ex-info "Cannot send on a closed channel" {:channel ch :builtin-kind "Channel_Closed"})))
             (cond
               (seq receivers)
               (let [[receiver rest-receivers] (queue-pop receivers)]
                 (swap! (:state ch) assoc :receivers rest-receivers)
                 [:receiver receiver])
               (< (count buffer) capacity)
               (do
                 (swap! (:state ch) update :buffer queue-conj value)
                 [:buffered])
               (alone?)
               [:alone]
               :else
               (do
                 (swap! (:state ch) update :senders queue-conj {:value value :ack ack})
                 [:wait ack]))))]
     (case (first deliver-now)
       :alone (if timed? false (throw (would-wait-alone "send")))
       :buffered (if timed? true nil)
       :receiver (do (deliver (second deliver-now) value) (if timed? true nil))
       :wait (let [result (if timed?
                            (deref (second deliver-now) (timeout-ms timeout) channel-timeout-signal)
                            @(second deliver-now))]
               (cond
                 (= result channel-closed-signal)
                 (throw (ex-info "Cannot send on a closed channel" {:channel ch :builtin-kind "Channel_Closed"}))

                 (= result channel-timeout-signal)
                 (do
                   (locking (:lock ch)
                     (swap! (:state ch) update :senders
                            (fn [q] (:out (queue-remove-first q #(identical? (:ack %) ack))))))
                   false)

                 :else (if timed? true nil)))))))

(defn channel-try-send [ch value]
  (locking (:lock ch)
    (let [{:keys [closed? receivers capacity buffer]} @(:state ch)]
      (when closed?
        (throw (ex-info "Cannot send on a closed channel" {:channel ch :builtin-kind "Channel_Closed"})))
      (cond
        (seq receivers)
        (let [[receiver rest-receivers] (queue-pop receivers)]
          (swap! (:state ch) assoc :receivers rest-receivers)
          (deliver receiver value)
          true)

        (< (count buffer) capacity)
        (do
          (swap! (:state ch) update :buffer queue-conj value)
          true)

        :else false))))

(defn channel-receive
  ([ch]
   (channel-receive ch nil))
  ([ch timeout]
   (let [out (promise)
         timed? (some? timeout)
         ready
         (locking (:lock ch)
           (let [{:keys [closed? senders buffer capacity]} @(:state ch)]
             (cond
               (seq buffer)
               (let [[value rest-buffer] (queue-pop buffer)
                     promote (when (and (pos? capacity) (seq senders))
                               (let [[sender rest-senders] (queue-pop senders)]
                                 (swap! (:state ch) assoc
                                        :senders rest-senders
                                        :buffer (queue-conj rest-buffer (:value sender)))
                                 sender))]
                 (when-not promote
                   (swap! (:state ch) assoc :buffer rest-buffer))
                 [:buffer value promote])
               (seq senders)
               (let [[sender rest-senders] (queue-pop senders)]
                 (swap! (:state ch) assoc :senders rest-senders)
                 [:sender sender])
               closed?
               [:closed]
               (alone?)
               [:alone]
               :else
               (do
                 (swap! (:state ch) update :receivers queue-conj out)
                 [:wait out]))))]
     (case (first ready)
       :alone (if timed? nil (throw (would-wait-alone "receive")))
       :buffer (let [[_ value promoted] ready]
                 (when promoted
                   (deliver (:ack promoted) true))
                 value)
       :sender (let [{:keys [value ack]} (second ready)]
                 (deliver ack true)
                 value)
       :closed (throw (ex-info "Cannot receive from a closed channel" {:channel ch :builtin-kind "Channel_Closed"}))
       :wait (let [result (if timed?
                            (deref (second ready) (timeout-ms timeout) channel-timeout-signal)
                            @(second ready))]
               (cond
                 (= result channel-closed-signal)
                 (throw (ex-info "Cannot receive from a closed channel" {:channel ch :builtin-kind "Channel_Closed"}))

                 (= result channel-timeout-signal)
                 (do
                   (locking (:lock ch)
                     (swap! (:state ch) update :receivers
                            (fn [q] (:out (queue-remove-first q #(identical? % out))))))
                   nil)

                 :else result))))))

(defn channel-try-receive [ch]
  (locking (:lock ch)
    (let [{:keys [senders buffer capacity]} @(:state ch)]
      (cond
        (seq buffer)
        (let [[value rest-buffer] (queue-pop buffer)
              promoted (when (and (pos? capacity) (seq senders))
                         (let [[sender rest-senders] (queue-pop senders)]
                           (swap! (:state ch) assoc
                                  :senders rest-senders
                                  :buffer (queue-conj rest-buffer (:value sender)))
                           sender))]
          (when-not promoted
            (swap! (:state ch) assoc :buffer rest-buffer))
          (when promoted
            (deliver (:ack promoted) true))
          value)

        (seq senders)
        (let [[sender rest-senders] (queue-pop senders)]
          (swap! (:state ch) assoc :senders rest-senders)
          (deliver (:ack sender) true)
          (:value sender))

        :else nil))))

(defn channel-close [ch]
  (locking (:lock ch)
    (let [{:keys [closed? senders receivers buffer]} @(:state ch)]
      (when-not closed?
        (swap! (:state ch) assoc :closed? true :senders (queue-empty)
               :receivers (if (seq buffer) receivers (queue-empty)))
        (doseq [{:keys [ack]} senders]
          (deliver ack channel-closed-signal))
        (when-not (seq buffer)
          (doseq [receiver receivers]
            (deliver receiver channel-closed-signal)))))
    nil))

;;
;; Forward declarations
;;
