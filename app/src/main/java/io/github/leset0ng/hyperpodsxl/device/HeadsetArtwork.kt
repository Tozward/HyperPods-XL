package io.github.leset0ng.hyperpodsxl.device

import io.github.leset0ng.hyperpodsxl.R
import io.github.leset0ng.hyperpodsxl.hook.HeadsetModels

val HeadsetModels.Model.pairArtwork: Int
    get() = if (this === HeadsetModels.AIRPODS_PRO_3) R.drawable.airpodspro3_pair else R.drawable.airpods5_pair

val HeadsetModels.Model.caseArtwork: Int
    get() = if (this === HeadsetModels.AIRPODS_PRO_3) R.drawable.airpodspro3_case else R.drawable.airpods5_case

val HeadsetModels.Model.miuixOpenCaseArtwork: Int
    get() = if (this === HeadsetModels.AIRPODS_PRO_3) R.drawable.miuix_airpodspro3_open_case else R.drawable.miuix_airpods_open_case
