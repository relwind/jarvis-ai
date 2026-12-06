# Signature stable des APK de test

## Pourquoi

Sans clé fixe, chaque build GitHub Actions génère sa propre clé de signature debug.
Android refuse alors d'installer la nouvelle version par-dessus l'ancienne
(« Application non installée ») : il faut désinstaller JARVIS et on perd les
modèles téléchargés (Vosk, Sherpa, Whisper, GGUF).

## Mise en place (une seule fois)

1. Sur GitHub, ouvre le dépôt → **Settings** → **Secrets and variables** → **Actions**.
2. Clique **New repository secret**.
3. Nom : `DEBUG_KEYSTORE_BASE64`
4. Valeur : le contenu du fichier `DEBUG_KEYSTORE_BASE64.txt` fourni (une seule longue ligne).
5. Enregistre.

Le workflow `android-apk.yml` utilise automatiquement cette clé si le secret existe.

> La première installation signée avec cette clé demandera encore une désinstallation.
> Ensuite, toutes les mises à jour s'installeront directement.

## Créer sa propre clé (facultatif)

```bash
keytool -genkeypair -keystore debug.keystore -storepass android -keypass android \
  -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
  -dname "CN=Android Debug,O=Android,C=US" -storetype PKCS12
base64 -w0 debug.keystore   # à coller dans le secret DEBUG_KEYSTORE_BASE64
```

Ne jamais committer le fichier `debug.keystore` dans le dépôt.
