package org.koaks.common.annotation

/** Marks an unstable Koaks API. Callers can opt in with `@OptIn(ExperimentalKoaksApi::class)`. */
@MustBeDocumented
@RequiresOptIn(
    message = "This Koaks API is experimental and may change or be removed. " +
        "Use @OptIn(ExperimentalKoaksApi::class) to opt in.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.ANNOTATION_CLASS,
    AnnotationTarget.CONSTRUCTOR,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.PROPERTY_GETTER,
    AnnotationTarget.PROPERTY_SETTER,
    AnnotationTarget.FIELD,
    AnnotationTarget.TYPEALIAS,
)
annotation class ExperimentalKoaksApi
