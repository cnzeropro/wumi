package org.zero.wumi.di

import javax.inject.Qualifier

/** 标注进程级协程作用域（SupervisorJob + Default + 异常日志兜底）：长生命周期后台调度用。 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ApplicationScope
