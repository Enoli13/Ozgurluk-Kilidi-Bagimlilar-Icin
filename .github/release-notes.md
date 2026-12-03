## Özgürlük Kilidi: Bağımlılar İçin v1.14

### Düzeltme: 2 saat ya da mola bitince geç kilitliyor, bazen hiç kilitlemiyordu
- Asıl sebep: Android kullanım kayıtlarını (Dijital Denge'nin kaynağı) birkaç ms–saniye gecikmeyle yazıyor. Uygulama her okumayı tam bir öncekinin bittiği andan başlattığı için geç yazılan bir "uygulama öne geldi" kaydı (ör. YouTube) sonsuza dek kaçırılıyordu; o uygulamada geçen süre hiç sayılmıyordu. Artık her okuma 1 dakika geriye örtüşüyor ve hiçbir kayıt kaçmıyor.
- Erişilebilirlik servisinin kendi ölçümü artık güvenlik ağı: sistem kayıtları bir şeyi kaçırsa bile hangisi büyükse o sayılır.
- Süre artık ~10 saniye yerine 1–2 saniyede güncelleniyor; mola sırasında da hesap sıcak tutuluyor, böylece mola bittiği an kilit kararı doğru veriliyor.

### Düzeltme: galeride düzenlerken / paylaşırken kilit ekranına atıyordu
- Galeriden "Düzenle" (HyperOS fotoğraf düzenleyicisi), paylaşım menüsü ve Android 15 fotoğraf seçicisi ayrı paketler. Bunlar açıldıktan 2 saniye sonra denetleyici onları "yasaklı uygulama" sanıp kilide atıyordu.
- Artık ana ekranda ikonu olmayan bu tür ekranlar, altta açık olan uygulamanın parçası sayılıyor: serbest bir uygulamadan açılınca serbest, 2 saate de sayılmıyor.

### Kurulum
```
adb install -r OzgurlukKilidi-BagimlilarIcin-v1.14.apk
```
Ya da APK'yı telefona indirip üzerine kur (ayarların ve modun silinmez).
