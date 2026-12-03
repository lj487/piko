package dev.piko.data.auth

import dev.piko.shared.viewer.ViewerSecrets
import java.io.File

/** 看片版查资料的密钥：用登录凭据那把 AndroidKeyStore 的密钥加密，存在不备份的目录里。 */
class AndroidViewerSecrets(private val directory: File) : ViewerSecrets {
    private fun file(name: String) = File(directory, name.filter { it.isLetterOrDigit() || it == '-' || it == '_' })

    override fun read(name: String): String? = runCatching {
        file(name).takeIf { it.isFile }?.readText()?.let(CredentialCipher::decrypt)
    }.getOrNull()

    override fun write(name: String, value: String) {
        runCatching {
            val target = file(name)
            if (value.isEmpty()) {
                target.delete()
                return
            }
            // 加密不成（密钥库坏了）就不存，不落明文
            val sealed = CredentialCipher.encrypt(value).takeIf(CredentialCipher::isEncrypted) ?: return
            directory.mkdirs()
            target.writeText(sealed)
        }
    }
}
