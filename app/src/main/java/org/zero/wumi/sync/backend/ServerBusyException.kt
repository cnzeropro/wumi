package org.zero.wumi.sync.backend

import java.io.IOException

/** 服务端限流（HTTP 503）。同步引擎据此做指数退避，与一般网络失败区分。 */
class ServerBusyException : IOException("server busy (503)")
