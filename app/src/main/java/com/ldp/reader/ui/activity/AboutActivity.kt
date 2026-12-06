package com.ldp.reader.ui.activity

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import com.ldp.reader.BuildConfig
import com.ldp.reader.R
import com.ldp.reader.databinding.ActivityAboutBinding
import com.ldp.reader.ui.base.BaseActivity
import com.ldp.reader.ui.theme.InkSystemBars

class AboutActivity : BaseActivity<ActivityAboutBinding>() {
    override fun getViewBinding(): ActivityAboutBinding {
        return ActivityAboutBinding.inflate(layoutInflater)
    }

    override fun initWidget() {
        super.initWidget()
        InkSystemBars.apply(this)
        binding.aboutHeader.inkHeaderTitle.setText(R.string.mine_about_title)
        val packageInfo = readPackageInfo()
        val versionName = packageInfo?.versionName ?: BuildConfig.VERSION_NAME
        val versionCode = packageInfo?.let { info -> PackageInfoCompat.getLongVersionCode(info) }
            ?: BuildConfig.VERSION_CODE.toLong()
        binding.aboutVersion.text = formatVersionName(versionName)
        binding.aboutVersionCode.text = versionCode.toString()
    }

    override fun initClick() {
        super.initClick()
        binding.aboutHeader.inkHeaderBack.setOnClickListener { finish() }
        // Developer diagnostics stay reachable without cluttering the reader-facing UI.
        binding.aboutVersionRow.setOnLongClickListener {
            SourceEngineActivity.start(this)
            true
        }
    }

    @Suppress("DEPRECATION")
    private fun readPackageInfo(): PackageInfo? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                packageManager.getPackageInfo(packageName, 0)
            }
        }.getOrNull()
    }

    internal companion object {
        fun formatVersionName(versionName: String?): String {
            val trimmed = versionName?.trim().orEmpty()
            if (trimmed.isEmpty()) return "v${BuildConfig.VERSION_NAME}"
            return if (trimmed.startsWith("v", ignoreCase = true)) trimmed else "v$trimmed"
        }
    }
}
