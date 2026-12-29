package cc.huxiao.backup.backup

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import cc.huxiao.backup.core.ItemManifest
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ContactsBackup {

    fun export(ctx: Context, outDir: File): ItemManifest {
        if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED)
            return ItemManifest("contacts", false, "未授予通讯录权限", 0)
        val item = ItemManifest("contacts", true, "", 0)
        return try {
            val vcards = StringBuilder()
            val cr = ctx.contentResolver
            // 按 contact 分组取 Data 表
            val contactIds = LinkedHashMap<Long, String>()
            cr.query(ContactsContract.Contacts.CONTENT_URI,
                arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME),
                null, null, ContactsContract.Contacts._ID)?.use { c ->
                while (c.moveToNext()) contactIds[c.getLong(0)] = c.getString(1) ?: ""
            }
            val dataProj = arrayOf(
                ContactsContract.Data.MIMETYPE,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Email.ADDRESS,
                ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Organization.COMPANY,
                ContactsContract.CommonDataKinds.Note.NOTE,
            )
            for ((id, name) in contactIds) {
                val tel = mutableListOf<String>()
                val email = mutableListOf<String>()
                var org = ""
                var note = ""
                cr.query(ContactsContract.Data.CONTENT_URI, dataProj,
                    "${ContactsContract.Data.CONTACT_ID}=?",
                    arrayOf(id.toString()), null)?.use { c ->
                    while (c.moveToNext()) {
                        when (c.getString(0)) {
                            ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE ->
                                c.getString(1)?.let { if (it !in tel) tel.add(it) }
                            ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE ->
                                c.getString(2)?.let { if (it !in email) email.add(it) }
                            ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE ->
                                org = c.getString(4) ?: ""
                            ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE ->
                                note = c.getString(5) ?: ""
                        }
                    }
                }
                vcards.append(vCard(name, tel, email, org, note))
            }
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val dest = File(outDir, "contacts_$ts.vcf")
            dest.writeText(vcards.toString())
            item.add(JSONObject().put("path", "contacts/${dest.name}")
                .put("format", "vcard3").put("size", dest.length())
                .put("sha256", cc.huxiao.backup.core.HashUtil.sha256(dest)))
            item.detail = "共 ${contactIds.size} 位联系人"
            item.count = contactIds.size
            item
        } catch (e: Exception) {
            item.fail("通讯录导出失败: ${e.message}")
        }
    }

    private fun vCard(name: String, tel: List<String>, email: List<String>, org: String, note: String): String {
        val sb = StringBuilder()
        sb.append("BEGIN:VCARD\nVERSION:3.0\n")
        sb.append("N:").append(name).append("\n")
        sb.append("FN:").append(name).append("\n")
        tel.forEach { sb.append("TEL;TYPE=CELL:").append(it).append("\n") }
        email.forEach { sb.append("EMAIL:").append(it).append("\n") }
        if (org.isNotEmpty()) sb.append("ORG:").append(org).append("\n")
        if (note.isNotEmpty()) sb.append("NOTE:").append(note.replace("\n", "\\n")).append("\n")
        sb.append("END:VCARD\n")
        return sb.toString()
    }
}
