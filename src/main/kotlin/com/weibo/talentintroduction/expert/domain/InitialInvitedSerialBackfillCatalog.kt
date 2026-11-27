package com.weibo.talentintroduction.expert.domain

data class InitialInvitedSerialEntry(
    val serialCode: String,
    val expertKey: String,
    val continentPrefix: Char,
    val seqNum: Int,
    val sourceCountry: String
)

/**
 * 2026-11-23《有效·已邀约专家总表（44人）》权威回填清单，与 V180 迁移保持逐条一致。
 */
object InitialInvitedSerialBackfillCatalog {
    val ENTRIES: List<InitialInvitedSerialEntry> = listOf(
        InitialInvitedSerialEntry("A2000", "0000-0003-2829-3645", 'A', 2000, "以色列"),
        InitialInvitedSerialEntry("A2001", "0000-0001-9514-4311", 'A', 2001, "印度"),
        InitialInvitedSerialEntry("A2002", "0000-0002-6412-9466", 'A', 2002, "巴基斯坦"),
        InitialInvitedSerialEntry("A2003", "0000-0001-5055-7964", 'A', 2003, "印度尼西亚"),
        InitialInvitedSerialEntry("A2004", "EMAIL-f3e8c3be9afe7ed9599", 'A', 2004, "沙特阿拉伯"),
        InitialInvitedSerialEntry("A2005", "EMAIL-7ff80a4eae21914eb26", 'A', 2005, "伊朗"),
        InitialInvitedSerialEntry("A2006", "EMAIL-e87cfdc5208a70fcd03", 'A', 2006, "沙特阿拉伯"),
        InitialInvitedSerialEntry("A2007", "EMAIL-778fef1b4354502b0c4", 'A', 2007, "以色列"),
        InitialInvitedSerialEntry("A2008", "0000-0002-2864-2609", 'A', 2008, "土耳其（伊斯坦布尔亚洲侧）"),
        InitialInvitedSerialEntry("A2009", "EMAIL-327d35597d4e867e7f1", 'A', 2009, "马来西亚"),
        InitialInvitedSerialEntry("A2010", "EMAIL-ecd68996d511e71cf64", 'A', 2010, "巴基斯坦"),
        InitialInvitedSerialEntry("A2011", "EMAIL-4f12b2f9d0fecc6f1c0", 'A', 2011, "也门"),
        InitialInvitedSerialEntry("E2000", "0000-0002-6382-7334", 'E', 2000, "土耳其（伊斯坦布尔欧洲侧）"),
        InitialInvitedSerialEntry("E2001", "0000-0003-2714-6627", 'E', 2001, "西班牙"),
        InitialInvitedSerialEntry("E2002", "EMAIL-52163917da80720b0cc", 'E', 2002, "西班牙"),
        InitialInvitedSerialEntry("E2003", "EMAIL-c6e2a0017b5e6dc8ad2", 'E', 2003, "英国"),
        InitialInvitedSerialEntry("E2004", "EMAIL-f4355ec915dbdf32cbc", 'E', 2004, "英国"),
        InitialInvitedSerialEntry("E2005", "EMAIL-f0ef0e9d78ec4c29ae7", 'E', 2005, "英国"),
        InitialInvitedSerialEntry("E2006", "EMAIL-arossily1@gmail.com", 'E', 2006, "德国"),
        InitialInvitedSerialEntry("E2007", "EMAIL-22578c54bf16fb86a20", 'E', 2007, "匈牙利"),
        InitialInvitedSerialEntry("E2008", "EMAIL-862c9b4dc57822f16d1", 'E', 2008, "意大利"),
        InitialInvitedSerialEntry("E2009", "EMAIL-b3aaeb9436d74ca14b6", 'E', 2009, "罗马尼亚"),
        InitialInvitedSerialEntry("E2010", "EMAIL-231631bb466c552a1b2", 'E', 2010, "葡萄牙"),
        InitialInvitedSerialEntry("E2011", "EMAIL-cff866255d03dc64cf3", 'E', 2011, "西班牙"),
        InitialInvitedSerialEntry("E2012", "EMAIL-56d31e8d2e3b3569143", 'E', 2012, "意大利（最近任职地）"),
        InitialInvitedSerialEntry("E2013", "EMAIL-7f3c8ee27ebe953346f", 'E', 2013, "塞尔维亚"),
        InitialInvitedSerialEntry("E2014", "EMAIL-a83b9ac685d82825e5b", 'E', 2014, "德国"),
        InitialInvitedSerialEntry("E2015", "EMAIL-c6ea9ca7f0d440d6fc9", 'E', 2015, "奥地利"),
        InitialInvitedSerialEntry("E2016", "EMAIL-1be52d123370514cc0d", 'E', 2016, "法国"),
        InitialInvitedSerialEntry("N2000", "EMAIL-dfee8ce57af5aa76d63", 'N', 2000, "美国"),
        InitialInvitedSerialEntry("N2001", "EMAIL-618b1b9e6e045791b22", 'N', 2001, "美国"),
        InitialInvitedSerialEntry("N2002", "EMAIL-282cd77665c723c2081", 'N', 2002, "美国"),
        InitialInvitedSerialEntry("N2003", "EMAIL-c0d6fffc4d2559b2211", 'N', 2003, "美国"),
        InitialInvitedSerialEntry("N2004", "EMAIL-84e8c7f849896440619", 'N', 2004, "加拿大"),
        InitialInvitedSerialEntry("S2000", "0000-0001-6651-9591", 'S', 2000, "巴西"),
        InitialInvitedSerialEntry("S2001", "0000-0002-1896-1745", 'S', 2001, "巴西"),
        InitialInvitedSerialEntry("S2002", "0000-0001-5833-1775", 'S', 2002, "巴西"),
        InitialInvitedSerialEntry("S2003", "EMAIL-9052e9b092d717d0d38", 'S', 2003, "巴西"),
        InitialInvitedSerialEntry("S2004", "EMAIL-fe009c74eadd08ec20f", 'S', 2004, "巴西"),
        InitialInvitedSerialEntry("S2005", "EMAIL-5cfc45f1a1209fa28f1", 'S', 2005, "巴西"),
        InitialInvitedSerialEntry("F2000", "0000-0003-0744-8564", 'F', 2000, "尼日利亚"),
        InitialInvitedSerialEntry("F2001", "0000-0001-7742-5195", 'F', 2001, "埃及"),
        InitialInvitedSerialEntry("F2002", "EMAIL-65d64c339b020ef2d59", 'F', 2002, "南非"),
        InitialInvitedSerialEntry("O2000", "EMAIL-a9d259221440f1d9a20", 'O', 2000, "澳大利亚")
    )
}
