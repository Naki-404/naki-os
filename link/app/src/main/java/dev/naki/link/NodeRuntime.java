package dev.naki.link;

/** Node.js (nodejs-mobile) inside the app process. Node can start only once per process. */
final class NodeRuntime {
    static {
        System.loadLibrary("c++_shared");
        System.loadLibrary("node");
        System.loadLibrary("nakinode");
    }

    private NodeRuntime() {}

    /** Runs Node with these arguments on the calling thread; returns its exit code. */
    static native int startNode(String[] args);
}
