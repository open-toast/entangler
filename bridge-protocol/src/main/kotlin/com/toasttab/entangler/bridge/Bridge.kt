package com.toasttab.entangler.bridge

import java.util.function.Function

/**
 * Use only JDK types for request values because the worker and bridge share no other classes across their class loaders.
 */
typealias Request = Map<String, Any?>

typealias Reply = Map<String, Any?>

typealias Bridge = Function<Request, Reply>
