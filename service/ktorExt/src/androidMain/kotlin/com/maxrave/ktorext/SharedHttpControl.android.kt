package com.maxrave.ktorext

actual fun evictSharedHttpConnections() {
    SharedOkHttp.evictAll()
}
