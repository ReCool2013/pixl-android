package com.pixl.manager

import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale

class SettingsActivity : AppCompatActivity() {

    companion object {
        const val PREF_NAME = "pixl_settings"
        const val KEY_LANG = "language"
        const val LANG_ZH_CN = "zh-CN"
        const val LANG_ZH_TW = "zh-TW"
        const val LANG_EN = "en"

        fun getSavedLang(context: Context): String {
            return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LANG, LANG_ZH_CN) ?: LANG_ZH_CN
        }

        fun saveLang(context: Context, lang: String) {
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LANG, lang)
                .apply()
        }

        @Suppress("DEPRECATION")
        fun applyLanguage(context: Context, lang: String) {
            val locale = when (lang) {
                LANG_ZH_TW -> Locale.TRADITIONAL_CHINESE
                LANG_EN -> Locale.ENGLISH
                else -> Locale.SIMPLIFIED_CHINESE
            }
            Locale.setDefault(locale)
            val config = Configuration(context.resources.configuration)
            config.setLocale(locale)
            // Android 13+ 推荐使用 LocaleManager，但此方式仍可用于进程内资源切换
            context.resources.updateConfiguration(config, context.resources.displayMetrics)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 应用已保存的语言
        val currentLang = getSavedLang(this)
        applyLanguage(this, currentLang)

        setContentView(R.layout.activity_settings)

        val langGroup = findViewById<RadioGroup>(R.id.langGroup)
        val radioZhCn = findViewById<RadioButton>(R.id.radioZhCn)
        val radioZhTw = findViewById<RadioButton>(R.id.radioZhTw)
        val radioEn = findViewById<RadioButton>(R.id.radioEn)
        val aboutText = findViewById<TextView>(R.id.aboutText)
        val btnBack = findViewById<TextView>(R.id.btnBack)

        // 设置当前语言选中项
        when (currentLang) {
            LANG_ZH_TW -> radioZhTw.isChecked = true
            LANG_EN -> radioEn.isChecked = true
            else -> radioZhCn.isChecked = true
        }

        // 关于信息
        val versionName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0.0"
        } catch (e: Exception) {
            "1.0.0"
        }
        aboutText.text = getString(R.string.settings_about_content, versionName)

        // 语言切换
        langGroup.setOnCheckedChangeListener { _, checkedId ->
            val newLang = when (checkedId) {
                R.id.radioZhTw -> LANG_ZH_TW
                R.id.radioEn -> LANG_EN
                else -> LANG_ZH_CN
            }
            if (newLang != currentLang) {
                saveLang(this, newLang)
                Toast.makeText(this, R.string.settings_lang_ok, Toast.LENGTH_SHORT).show()
                // 重建 Activity 以应用新语言
                recreate()
            }
        }

        // 返回按钮
        btnBack.setOnClickListener {
            finish()
        }
    }
}
