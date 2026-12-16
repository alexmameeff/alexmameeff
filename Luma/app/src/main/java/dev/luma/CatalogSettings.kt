package dev.luma

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.WindowManager
import android.widget.*
import kotlinx.coroutines.*

class CatalogSettings : Screen() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val p = app.prefs
        with(column(true)) {
            label("Настройки Luma 1.1", 25f)
            button("Первая настройка · Realme") { startActivity(Intent(context, GuideActivity::class.java)) }
            button("Перенос данных · экспорт и импорт") { startActivity(Intent(context, BackupActivity::class.java)) }
            button("TorrServer и внешний плеер") { startActivity(Intent(context, PlaybackSettings::class.java)) }
            button("Трекеры, вход и сеть") { startActivity(Intent(context, MainActivity::class.java)) }
            label("Режим интерфейса")
            val mode = control(Spinner(context).apply {
                adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                    arrayOf("Автоматически", "Телевизор", "Смартфон"))
                setSelection(p.getInt("mode", 0))
            })
            label("Каталог TMDB", 21f)
            label(if (app.hasTmdb) "Ключ сохранён. Для замены введите новый." else
                "Введите API Read Access Token или ключ API v3. Без ключа доступны классика и поиск раздач.", 14f)
            val token = control(EditText(context).apply {
                setSingleLine()
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                isSaveEnabled = false
                importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
                hint = "Ключ или токен TMDB"
            })
            val remove = control(CheckBox(context).apply { text = "Удалить сохранённый ключ" })
            label("Домен API · сюда отправляется ключ")
            val api = control(EditText(context).apply { setSingleLine(); setText(p.getString("api", API_BASE)) })
            label("Домен постеров · без ключа")
            val art = control(EditText(context).apply { setSingleLine(); setText(p.getString("art", ART_BASE)) })
            label("Указывайте только доверенные HTTPS-домены без пути. При смене домена API ключ нужно ввести заново.", 14f)
            val save = button("Сохранить и вернуться") {}
            save.setOnClickListener {
                val endpoint = mirror(api.text.toString())
                val image = mirror(art.text.toString())
                val value = token.text.toString().trim().removePrefix("Bearer ").trim()
                val forget = remove.isChecked
                val choice = mode.selectedItemPosition
                if (endpoint == null || image == null) {
                    message("Нужны два адреса вида https://example.org/")
                    return@setOnClickListener
                }
                if (!forget && value.isEmpty() && app.hasTmdb && p.getString("api", API_BASE) != endpoint.toString()) {
                    message("Введите ключ для нового домена или отметьте удаление ключа")
                    return@setOnClickListener
                }
                if (!forget && value.any { it.code !in 33..126 }) {
                    message("В ключе есть недопустимые символы")
                    return@setOnClickListener
                }
                save.isEnabled = false
                scope.launch {
                    try {
                        val encoded = if (value.isNotEmpty() && !forget) withContext(Dispatchers.IO) {
                            Credential.encrypt(value, endpoint)
                        } else null
                        val editor = p.edit().putInt("mode", choice).putString("api", endpoint.toString())
                            .putString("art", image.toString())
                        if (forget) editor.remove("credential")
                        else if (encoded != null) editor.putString("credential", encoded)
                        editor.apply()
                        token.text.clear()
                        finish()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        message("Не удалось сохранить ключ в Android Keystore")
                        save.isEnabled = true
                    }
                }
            }
            button("Очистить кэш каталога") {
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { app.library.clearCache() }
                        app.posters.clear()
                        message("Кэш удалён. Избранное и история сохранены.")
                    } catch (e: android.database.SQLException) {
                        message("Не удалось очистить кэш")
                    }
                }
            }
            label("Данные и постеры")
            addView(ImageView(context).apply {
                setImageResource(R.drawable.tmdb)
                contentDescription = "TMDB"
            }, LinearLayout.LayoutParams(dp(154), dp(20)))
            label("This product uses the TMDB API but is not endorsed or certified by TMDB.", 13f)
        }
    }
}
