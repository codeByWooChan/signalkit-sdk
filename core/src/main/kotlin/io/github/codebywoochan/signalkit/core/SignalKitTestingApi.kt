package io.github.codebywoochan.signalkit.core

/** Marks APIs meant only for tests and benchmarks. Do not use them in production code. */
@RequiresOptIn(message = "This SignalKit API is for tests and benchmarks only", level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS, AnnotationTarget.PROPERTY)
public annotation class SignalKitTestingApi
