package dev.luma

import org.json.JSONObject

internal class BackupStore(private val app: Luma) {
    fun snapshot(): BackupData {
        val p = JSONObject(app.prefs.all).apply { remove("credential") }
        BackupData.validate(p)
        val endpoint = requireNotNull(mirror(p.optString("api", API_BASE)))
        val token = app.prefs.getString("credential", null)?.let { Credential.decrypt(it, endpoint) }.orEmpty()
        val data = BackupData(p, token, app.sessions.exportCookies(), app.library.snapshot())
        return BackupData.decode(data.encode())
    }

    private fun replacePrefs(values: JSONObject) {
        val edit = app.prefs.edit().clear()
        for (k in values.keys()) when (val v = values.get(k)) {
            is String -> edit.putString(k, v)
            is Int -> edit.putInt(k, v)
            is Boolean -> edit.putBoolean(k, v)
            else -> error("Неизвестный тип настройки")
        }
        check(edit.commit())
    }

    fun restore(data: BackupData) {
        val values = JSONObject(data.settings.toString())
        BackupData.validate(values)
        if (data.token.isNotEmpty()) values.put("credential", Credential.encrypt(data.token, data.api))
        val oldPrefs = JSONObject(app.prefs.all)
        val sessions = app.sessions
        val oldCookies = sessions.exportCookies()
        var replaced = false
        try {
            app.library.restore(data.library) {
                replaced = true
                sessions.importCookies(data.cookies)
                replacePrefs(values)
            }
        } catch (e: Exception) {
            if (replaced) {
                val ok = runCatching { sessions.importCookies(oldCookies) }.isSuccess
                if (!runCatching { replacePrefs(oldPrefs) }.isSuccess || !ok)
                    throw TrackerError("Сбой восстановления. Проверьте настройки и повторите импорт из копии")
            }
            throw e
        }
        app.configure(values.optInt("dns"), values.optInt("proxy"), values.optString("host"), values.optInt("port", 1080))
        app.posters.clear()
    }
}