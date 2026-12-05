package app.universal.patch.manager.domain.manager

import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Provider
import java.security.cert.X509Certificate
import org.bouncycastle.asn1.ASN1Encoding
import org.bouncycastle.asn1.DERBMPString
import org.bouncycastle.asn1.DEROctetString
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.crypto.util.PBKDF2Config
import org.bouncycastle.pkcs.PKCS12PfxPduBuilder
import org.bouncycastle.pkcs.jcajce.JcaPKCS12SafeBagBuilder
import org.bouncycastle.pkcs.jcajce.JcePKCS12MacCalculatorBuilder
import org.bouncycastle.pkcs.jcajce.JcePKCSPBEOutputEncryptorBuilder

/** Encode the same single-password backup format used by Reseam. */
internal fun buildPkcs12Keystore(
    alias: String,
    password: String,
    privateKey: PrivateKey,
    certificates: List<X509Certificate>,
    provider: Provider
): ByteArray {
    val passwordChars = password.toCharArray()
    val iterations = 100_000
    val encryptor = JcePKCSPBEOutputEncryptorBuilder(NISTObjectIdentifiers.id_aes256_CBC)
        .setProvider(provider)
        .setPRF(PBKDF2Config.PRF_SHA256)
        .setIterationCount(iterations)
    val mac = JcePKCS12MacCalculatorBuilder(NISTObjectIdentifiers.id_sha256)
        .setProvider(provider)
        .setIterationCount(iterations)

    // Match the private key and leaf certificate using the PKCS12 local key ID.
    val keyId = DEROctetString(MessageDigest.getInstance("SHA-1").digest(certificates.first().encoded))
    val friendlyName = DERBMPString(alias)
    val keyBag = JcaPKCS12SafeBagBuilder(privateKey, encryptor.build(passwordChars))
        .addBagAttribute(PKCSObjectIdentifiers.pkcs_9_at_friendlyName, friendlyName)
        .addBagAttribute(PKCSObjectIdentifiers.pkcs_9_at_localKeyId, keyId)
        .build()
    val certificateBags = certificates.mapIndexed { index, certificate ->
        JcaPKCS12SafeBagBuilder(certificate).apply {
            if (index == 0) {
                addBagAttribute(PKCSObjectIdentifiers.pkcs_9_at_friendlyName, friendlyName)
                addBagAttribute(PKCSObjectIdentifiers.pkcs_9_at_localKeyId, keyId)
            }
        }.build()
    }.toTypedArray()
    return PKCS12PfxPduBuilder()
        .addData(keyBag)
        .addEncryptedData(encryptor.build(passwordChars), certificateBags)
        .build(mac, passwordChars)
        .getEncoded(ASN1Encoding.DER) // Reseam requires definite-length DER.
}
