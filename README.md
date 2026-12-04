# Anime Music™ (Android Nativo)

Aplicativo Android nativo em Kotlin que empacota toda a interface localmente dentro do APK, utiliza cache nativo em SQLite + disco para listas/metadados/capas, reproduz músicas em segundo plano com **Media3 ExoPlayer** (controles na tela de bloqueio e notificação) e salva downloads direto em `Music/Anime Music`.

## Como compilar o APK pelo GitHub

1. Atualize o Worker (`../anime-music-drive/worker.js`) no painel da Cloudflare para ativar os endpoints `/api/app/session`, `/api/app/config` e streaming `GET /api/play` com `Range`.
2. Envie esta pasta (`criar aplicativo`) para um repositório no GitHub (branch `main`).
3. No GitHub, abra a aba **Actions** -> workflow **Build Anime Music APK**.
4. Ao terminar, baixe o artefato **Anime-Music-APK** (`Anime-Music.apk`) e instale no Android.

> Para gerar uma Release pública automática no GitHub, crie uma tag `v1.0.0` (`git tag v1.0.0 && git push --tags`).

## Como atualizar o layout do APK após alterar o `worker.js`

Execute na raiz desta pasta:

```bash
node scripts/sync-web-assets.mjs
```

Isso re-extrai a interface do `worker.js` para `app/src/main/assets/www/index.html` preservando todas as pontes nativas.

## Segurança opcional (`APP_CLIENT_KEY`)

Se quiser restringir `/api/app/session` apenas aos seus APKs compilados:
1. Na Cloudflare (Settings -> Variables and Secrets do Worker), crie um Secret `APP_CLIENT_KEY` com uma chave aleatória forte.
2. No GitHub (Settings -> Secrets and variables -> Actions), crie o secret `APP_CLIENT_KEY` com o **mesmo valor**.
3. Rode o workflow novamente para compilar o APK.
