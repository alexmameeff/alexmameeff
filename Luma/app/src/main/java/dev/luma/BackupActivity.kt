package dev.luma

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.*
import kotlinx.coroutines.*

class BackupActivity : Screen() {
    private lateinit var password: EditText
    private lateinit var repeat: EditText
    private lateinit var export: Button
    private lateinit var restore: Button
    private lateinit var status: TextView
    private var pending: ByteArray? = null
    private var dialog: AlertDialog? = null
    private var busy = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        pending = lastNonConfigurationInstance as? ByteArray
        with(column(true)) {
            label("Перенос данных", 24f)
            label("В копию входят настройки, активные cookies, ключ TMDB, избранное и история. Файл JSON зашифрован. Без пароля восстановить данные нельзя.", 15f)
            fun secret(hintText: String) = control(EditText(context).apply {
                hint = hintText
                setSingleLine()
                filters = arrayOf(InputFilter.LengthFilter(256))
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                isSaveEnabled = false
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            })
            password = secret("Пароль копии · от 12 символов")
            repeat = secret("Повтор пароля · только для экспорта")
            export = button("Экспорт в JSON") { createBackup() }.apply { primary() }
            restore = button("Импорт из JSON") { chooseBackup() }
            label("Используйте собственную копию. Импорт заменит текущие данные. Перед переносом с телефона на ТВ лучше выбрать автоматический режим интерфейса.", 14f)
            status = label("", 15f)
            status.setTextColor(0xff8ee8d8.toInt())
        }
    }

    private fun valid(): Boolean {
        if (password.length() !in 12..256 || password.text.isBlank()) {
            message("Введите пароль из 12–256 символов")
            return false
        }
        return true
    }

    private fun runTransfer(label: String, task: suspend () -> Unit) {
        if (busy) return
        busy = true
        status.text = label
        export.isEnabled = false
        restore.isEnabled = false
        password.isEnabled = false
        repeat.isEnabled = false
        scope.launch {
            try {
                task()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status.text = when (e) {
                    is TrackerError -> e.message
                    is ActivityNotFoundException -> "Нет системного выбора файлов. Установите файловый менеджер с поддержкой документов."
                    is java.io.IOException, is SecurityException -> "Не удалось прочитать или записать файл. Проверьте разрешения и свободное место."
                    else -> "Операция не завершена. Проверьте файл, пароль и доступ к хранилищу."
                }
            } finally {
                busy = false
                export.isEnabled = true
                restore.isEnabled = true
                password.isEnabled = true
                repeat.isEnabled = true
            }
        }
    }

    private fun passphrase(): CharArray {
        val chars = CharArray(password.length()) { password.text[it] }
        password.text.clear()
        repeat.text.clear()
        return chars
    }

    private fun createBackup() {
        if (!valid()) return
        if (!android.text.TextUtils.equals(password.text, repeat.text)) return message("Пароли не совпадают")
        val chars = passphrase()
        runTransfer("Подготовка и шифрование копии…") {
            pending = try {
                withContext(Dispatchers.IO) { PortableBackup.seal(BackupStore(app).snapshot(), chars) }
            } finally { chars.fill(' ') }
            status.text = "Выберите место для сохранения"
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/json").putExtra(Intent.EXTRA_TITLE, "Luma-${System.currentTimeMillis()}.json"), 501)
        }
    }

    private fun chooseBackup() {
        if (!valid()) return
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        try {
            startActivityForResult(pick, 502)
        } catch (e: ActivityNotFoundException) {
            try {
                startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("*/*"), 502)
            } catch (ignored: ActivityNotFoundException) {
                message("Установите файловый менеджер с выбором документов")
            }
        }
    }

    override fun onRetainNonConfigurationInstance(): Any? = pending

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null || uri.scheme != "content") {
            pending = null
            status.text = "Файл не выбран"
            return
        }
        if (requestCode == 501) {
            val bytes = pending ?: return message("Повторите экспорт")
            pending = null
            runTransfer("Запись копии…") {
                withContext(Dispatchers.IO) {
                    val stream = contentResolver.openOutputStream(uri, "wt") ?: throw java.io.IOException()
                    stream.use { it.write(bytes) }
                }
                status.text = "Копия сохранена. Сохраните пароль отдельно от файла."
            }
        } else if (requestCode == 502) readBackup(uri)
    }

    private fun readBackup(uri: Uri) {
        if (!valid()) return
        val chars = passphrase()
        runTransfer("Проверка пароля и содержимого…") {
            val backup = try {
                withContext(Dispatchers.IO) {
                    val bytes = contentResolver.openInputStream(uri)?.use { PortableBackup.read(it) }
                        ?: throw java.io.IOException()
                    try {
                        PortableBackup.open(bytes, chars)
                    } catch (e: Exception) {
                        throw TrackerError("Неверный пароль, повреждённый файл или несовместимая копия. Данные не изменены.")
                    }
                }
            } finally { chars.fill(' ') }
            status.text = "Копия проверена. Подтвердите замену данных."
            val p = backup.settings
            val sources = Tracker.entries.filter { p.optBoolean(it.key + "On", it == Tracker.RUTOR) }
                .joinToString("\n") { it.label + " · " + p.optString(it.key + "Root", it.base) }
            val summary = listOf("В избранном · ${backup.library.count { it.liked > 0 }}",
                "В истории · ${backup.library.count { it.watched > 0 }}", "Cookies · ${backup.cookies.size}",
                "TMDB · ${backup.api.host}", "TorrServer · ${p.optString("server", DEFAULT_SERVER)}",
                if (p.optInt("proxy") != 0) "Прокси · ${p.optString("host")}" else "Без прокси",
                sources, "Настройки, сессии, избранное и история на этом устройстве будут заменены.")
                .filter { it.isNotBlank() }.joinToString("\n")
            dialog = AlertDialog.Builder(this@BackupActivity).setTitle("Восстановить копию?")
                .setMessage(summary)
                .setOnCancelListener { status.text = "Импорт отменён" }
                .setNegativeButton("Отмена") { _, _ -> status.text = "Импорт отменён" }
                .setPositiveButton("Заменить") { _, _ -> applyBackup(backup) }.show()
        }
    }

    private fun applyBackup(data: BackupData) {
        runTransfer("Восстановление…") {
            withContext(Dispatchers.IO + NonCancellable) { BackupStore(app).restore(data) }
            message("Данные восстановлены. При необходимости повторите вход на сайтах.")
            startActivity(Intent(this@BackupActivity, HomeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        }
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }
}
