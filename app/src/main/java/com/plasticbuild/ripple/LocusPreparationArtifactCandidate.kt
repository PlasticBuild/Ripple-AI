package com.plasticbuild.ripple

/** Exact host-reviewed artifact candidate. This object is NOT an enabled production catalog. */
internal object LocusPreparationArtifactCandidate {
    const val productionEnabled=false
    val plan=LocusPreparationPlan(
        LocusCompiledPlan.Model("aeab7adad5996af68f623c03ac1ff6c2c33870eb708767cdc6582a32e898eca2", "7de1838c87a5349b016c26a1c3f7d2bc400a3d485f95ef39a7059ffd734977a0", "95a3d4f02306e01ad6df362c686a93c62029047d6de1965db35207e914e3f2bb", "69430e748cfedeebc89e72a6365314a0b5e5e89dc593b8fd8d4ead1270d5aef5", "a5d85b6dcc535e6b93115a9ef287e6132fdbf30270da6218194ba742261173c7", "27225450ac9c6529872ee1924fcb0962ff5634834f817040f444118116f4e516"),
        "c50c388c071e5479eaf012163fe0c39ab04f46c28d83e39969fd51b381f2b118", "b6cab346f422c0a7575bdb9663b5543463038cd54fe0bacfaba33c908a850182",listOf(
            LocusPreparationPlan.FilePin("bundle/base/chat_template.json",5502L,"6f8a6a55027e3da5160105556cda5dd69f6423f1c32645f6730d32de7773d0c4",LocusPreparationPlan.Role.METADATA),
            LocusPreparationPlan.FilePin("bundle/base/config.json",1505L,"bec4b3d446efa05807365c9e1cec03ac590836879d02f3a6da879971154bdd3b",LocusPreparationPlan.Role.METADATA),
            LocusPreparationPlan.FilePin("bundle/base/generation_config.json",269L,"1e241830b48b397cb0900101421df5450baddc7adf01e5fc86b5615865f3bae4",LocusPreparationPlan.Role.METADATA),
            LocusPreparationPlan.FilePin("bundle/base/preprocessor_config.json",390L,"27225450ac9c6529872ee1924fcb0962ff5634834f817040f444118116f4e516",LocusPreparationPlan.Role.METADATA),
            LocusPreparationPlan.FilePin("bundle/base/tokenizer.json",7032403L,"a5d85b6dcc535e6b93115a9ef287e6132fdbf30270da6218194ba742261173c7",LocusPreparationPlan.Role.METADATA),
            LocusPreparationPlan.FilePin("bundle/base/tokenizer_config.json",10868L,"c2da771801886ad9ae98181793ffd3dfb7f1af30f6f7c6a4e15d7dbba52e2399",LocusPreparationPlan.Role.METADATA),
            LocusPreparationPlan.FilePin("bundle/base/video_preprocessor_config.json",385L,"7768af27c1fafa9cc9011c1dc20067e03f8915e03b63504550e11d5066986d13",LocusPreparationPlan.Role.METADATA),
            LocusPreparationPlan.FilePin("bundle/base/vocab.json",2776833L,"ca10d7e9fb3ed18575dd1e277a2579c16d108e32f27439684afa0e10b1440910",LocusPreparationPlan.Role.METADATA),
            LocusPreparationPlan.FilePin("bundle/learned.safetensors",627056944L,"b6cab346f422c0a7575bdb9663b5543463038cd54fe0bacfaba33c908a850182",LocusPreparationPlan.Role.LEARNED),
            LocusPreparationPlan.FilePin("bundle/locus/locus_config.json",530L,"9aabc6ac30d622a12144f3a958492c3adb9571a9849529789eca7ad50d5d773f",LocusPreparationPlan.Role.METADATA),
            LocusPreparationPlan.FilePin("bundle/manifest.json",5154L,"c50c388c071e5479eaf012163fe0c39ab04f46c28d83e39969fd51b381f2b118",LocusPreparationPlan.Role.MANIFEST),
            LocusPreparationPlan.FilePin("bundle/original-manifest.json",2615L,"aeab7adad5996af68f623c03ac1ff6c2c33870eb708767cdc6582a32e898eca2",LocusPreparationPlan.Role.ORIGINAL_PROVENANCE),
            LocusPreparationPlan.FilePin("bundle/original-selection.json",117743L,"69430e748cfedeebc89e72a6365314a0b5e5e89dc593b8fd8d4ead1270d5aef5",LocusPreparationPlan.Role.ORIGINAL_PROVENANCE)
        ),"f429972f94475acd47efd90ff6c0ce2f6d6be683a8b1fb62799905dc4fe10e7a")
}
