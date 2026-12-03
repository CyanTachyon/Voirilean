# Voirilean 个人工作区

本工作区由 Voirilean 中央服务器为您个人生成，内置服务器地址与个人工作凭据（`.voirilean/credentials.json`），无需本地维护 Git 仓库或 Lean 构建缓存。

## 快速使用

Linux / macOS：
```sh
./scripts/vl.sh cards --ready
./scripts/vl.sh card <CARD_ID>
./scripts/vl.sh start <CARD_ID>
./scripts/vl.sh status
```

Windows PowerShell：
```powershell
.\scripts\vl.ps1 cards --ready
.\scripts\vl.ps1 start <CARD_ID>
```

请妥善保管 `.voirilean/credentials.json` 中的 `userUuid`，不要将其提交到公开仓库。
