import Foundation
import CryptoKit
import Network
import Security
import ComposeApp

/// Installs native iOS CryptoKit, Keychain, and NWBrowser (_easebeam._tcp) bridges
/// into the Kotlin Multiplatform shared module.
enum IosPlatformSetup {
    static func installBridges() {
        IosCryptoRegistry.shared.bridge = SwiftCryptoBridge()
        IosKeychainRegistry.shared.bridge = SwiftKeychainBridge()
        IosDiscoveryRegistry.shared.bridge = SwiftDiscoveryBridge()
    }
}

private final class SwiftCryptoBridge: NSObject, IosCryptoBridge {
    func sha256(data: KotlinByteArray) -> KotlinByteArray {
        let digest = SHA256.hash(data: data.toData())
        return Data(digest).toKotlinByteArray()
    }

    func hmacSha256(key: KotlinByteArray, message: KotlinByteArray) -> KotlinByteArray {
        let mac = HMAC<SHA256>.authenticationCode(
            for: message.toData(),
            using: SymmetricKey(data: key.toData())
        )
        return Data(mac).toKotlinByteArray()
    }

    func generateEcP256KeyPair() -> EcKeyPairData {
        let priv = P256.KeyAgreement.PrivateKey()
        return EcKeyPairData(
            privateHandle: priv,
            publicX963: priv.publicKey.x963Representation.toKotlinByteArray()
        )
    }

    func ecdhFromScalarAndPeer(privateScalarHex: String, peerPubX963: KotlinByteArray) -> KotlinByteArray {
        guard let rawPriv = Data(hexString: privateScalarHex),
              let priv = try? P256.KeyAgreement.PrivateKey(rawRepresentation: rawPriv),
              let pub = try? P256.KeyAgreement.PublicKey(x963Representation: peerPubX963.toData()),
              let secret = try? priv.sharedSecretFromKeyAgreement(with: pub) else {
            return KotlinByteArray(size: 0)
        }
        return secret.withUnsafeBytes { Data($0).toKotlinByteArray() }
    }

    func ecdhSharedSecret(keyPair: EcKeyPairData, peerPubX963: KotlinByteArray) -> KotlinByteArray {
        guard let priv = keyPair.privateHandle as? P256.KeyAgreement.PrivateKey,
              let pub = try? P256.KeyAgreement.PublicKey(x963Representation: peerPubX963.toData()),
              let secret = try? priv.sharedSecretFromKeyAgreement(with: pub) else {
            return KotlinByteArray(size: 0)
        }
        return secret.withUnsafeBytes { Data($0).toKotlinByteArray() }
    }

    func encryptAesGcm(key: KotlinByteArray, iv: KotlinByteArray, plaintext: KotlinByteArray, aad: KotlinByteArray) -> KotlinByteArray {
        let nonce = try! AES.GCM.Nonce(data: iv.toData())
        let sealed = try! AES.GCM.seal(
            plaintext.toData(),
            using: SymmetricKey(data: key.toData()),
            nonce: nonce,
            authenticating: aad.toData()
        )
        return (sealed.ciphertext + sealed.tag).toKotlinByteArray()
    }

    func decryptAesGcm(key: KotlinByteArray, iv: KotlinByteArray, ciphertextWithTag: KotlinByteArray, aad: KotlinByteArray) -> KotlinByteArray {
        let raw = ciphertextWithTag.toData()
        let ct = raw.prefix(raw.count - 16)
        let tag = raw.suffix(16)
        let nonce = try! AES.GCM.Nonce(data: iv.toData())
        let box = try! AES.GCM.SealedBox(nonce: nonce, ciphertext: ct, tag: tag)
        let plain = try! AES.GCM.open(box, using: SymmetricKey(data: key.toData()), authenticating: aad.toData())
        return plain.toKotlinByteArray()
    }

    func randomBytes(count: Int32) -> KotlinByteArray {
        var bytes = [UInt8](repeating: 0, count: Int(count))
        _ = SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes)
        return Data(bytes).toKotlinByteArray()
    }
}

private final class SwiftKeychainBridge: NSObject, IosKeychainBridge {
    private let service = "io.easebeam.companion"
    private let account = "vault_v1"

    func read() -> String? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var result: AnyObject?
        guard SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess,
              let data = result as? Data else { return nil }
        return String(data: data, encoding: .utf8)
    }

    func write(content: String) {
        let data = Data(content.utf8)
        clear()
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        SecItemAdd(query as CFDictionary, nil)
    }

    func clear() {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
        SecItemDelete(query as CFDictionary)
    }
}

private final class SwiftDiscoveryBridge: NSObject, IosDiscoveryBridge {
    private var browser: NWBrowser?

    func start(onUpdate: @escaping ([DiscoveredTv]) -> Void) {
        stop()
        let params = NWParameters()
        params.includePeerToPeer = false
        let browser = NWBrowser(for: .bonjourWithTXTRecord(type: "_easebeam._tcp", domain: nil), using: params)
        browser.browseResultsChangedHandler = { results, _ in
            var list: [DiscoveredTv] = []
            for res in results {
                guard case .service(let name, _, _, _) = res.endpoint else { continue }
                var txt: [String: String] = [:]
                if case .bonjour(let record) = res.metadata {
                    for key in ["id", "name", "port", "appVer", "abi", "codec", "codecVer", "enabled"] {
                        if let val = record.dictionary[key] { txt[key] = val }
                    }
                }
                let host = "\(name).local"
                let port = Int32(txt["port"] ?? "49152") ?? 49152
                let id = txt["id"] ?? "\(host):\(port)"
                list.append(DiscoveredTv(
                    instanceId: id,
                    name: txt["name"] ?? name,
                    host: host,
                    port: port,
                    appVersion: txt["appVer"] ?? "",
                    abi: txt["abi"] ?? "",
                    codecInstalled: txt["codec"] == "1",
                    codecVersion: txt["codecVer"],
                    enabled: txt["enabled"] != "0"
                ))
            }
            DispatchQueue.main.async { onUpdate(list) }
        }
        browser.start(queue: .global(qos: .userInitiated))
        self.browser = browser
    }

    func stop() {
        browser?.cancel()
        browser = nil
    }
}

private extension KotlinByteArray {
    func toData() -> Data {
        var data = Data(count: Int(size))
        for i in 0..<Int(size) {
            data[i] = UInt8(bitPattern: get(index: Int32(i)))
        }
        return data
    }
}

private extension Data {
    func toKotlinByteArray() -> KotlinByteArray {
        let arr = KotlinByteArray(size: Int32(count))
        for (idx, b) in enumerated() {
            arr.set(index: Int32(idx), value: Int8(bitPattern: b))
        }
        return arr
    }

    init?(hexString: String) {
        guard hexString.count % 2 == 0 else { return nil }
        var data = Data(capacity: hexString.count / 2)
        var i = hexString.startIndex
        while i < hexString.endIndex {
            let next = hexString.index(i, offsetBy: 2)
            guard let byte = UInt8(hexString[i..<next], radix: 16) else { return nil }
            data.append(byte)
            i = next
        }
        self = data
    }
}
