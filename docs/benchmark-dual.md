# 雙軌（離線＋Azure）量測

結果還沒產生：需要在有測試資料（`datasets/`、`testdata/`）和 Azure 金鑰的電腦上執行：

```powershell
# PowerShell（Windows）：先錄一次 Azure 的定稿（約 32 分鐘聲音，Azure F0 免費額度內）
python tools\dual\azure_finals.py
# 再用離線引擎重跑並比較，會覆寫這個檔案
.\gradlew :desktop:run --args="--models C:/code/sherpa-cache --dual tools/dual/results/azure_finals.json"
```

做法見 ADR-048。
