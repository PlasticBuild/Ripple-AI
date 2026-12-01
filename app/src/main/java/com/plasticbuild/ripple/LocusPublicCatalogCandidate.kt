package com.plasticbuild.ripple

/** Prepared typed registration. Publication/physical and actual rebuilt-native bindings are separate gates. */
internal object LocusPublicCatalogCandidate {
    const val physicalAndHostingBound = true
    const val nativeBindingBound = true
    private val nativePins:List<LocusNpuCatalog.NativePin> = listOf(LocusNpuCatalog.NativePin("libripple_locus_android.so", 15305880L, "3727d1baf4791e6ddd740a87350ce3884c6635af463c80e5beaf9d977cead70e"), LocusNpuCatalog.NativePin("libripple_qnn_stage.so", 3058888L, "44b8bf369cd83169c909945485edb5bea31f4f5c29680d22d9fbb7596daaac08"))
    fun entries():List<LocusNpuCatalog.Entry> {
        if (!physicalAndHostingBound || !nativeBindingBound) return emptyList()
        check(LocusNpuTransportCandidate.publicationBound)
        val entry=LocusNpuCatalog.Entry(LocusGeneratedCatalogCandidate.plan,LocusPreparationArtifactCandidate.plan,nativePins)
        check(entry.id==LocusNpuTransportCandidate.plan.catalogId)
        check(entry.preparation.identity==LocusNpuTransportCandidate.plan.preparationId)
        return listOf(entry)
    }
}
