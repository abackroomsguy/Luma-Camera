# Luma Camera for Realme 8 5G

This directory holds a legacy prebuilt APK artifact. Current source uses the
universal runtime lens policy: it discovers the rear cameras and picks the
main camera as the `1.0×` anchor, so a phone whose only useful rear camera is
main zooms digitally without requiring a model-specific profile. Realme lists
separate macro and portrait sensors, with no ultrawide or telephoto module.
Actual Camera2 capabilities are shown in Camera diagnostics.

Requires Android 12 or later. This APK was built and signature-checked.
Physical camera operation still needs testing on the handset.

[Realme hardware specifications](https://www.realme.com/my/realme-8-5g/specs)

## Laptop AI over USB

Run the existing desktop backend on loopback and forward its HTTPS port
through ADB. Use a separate state directory to preserve existing pairings.

```sh
desktop/start.sh serve --host 127.0.0.1 --port 18743 --state "$HOME/.local/state/luma-usb-ai"
```

With the Realme connected, run the following in a second terminal. Repeat the
ADB command if USB reconnects and the reverse mapping disappears.

```sh
adb -s <serial> reverse tcp:18743 tcp:18743
desktop/start.sh pair-qr --state "$HOME/.local/state/luma-usb-ai" --address 127.0.0.1:18743
```

Scan the one-use QR in Luma under **Settings → Paired desktop**. Choose a
desktop enhancement mode, then use **Enhance** from the camera gallery or
explicitly enable automatic uploads in Desktop Ultra.

The physical RMX3241 completed a paired HTTPS upload, Signature development
and download of a generated 960×720 image in 5.45 seconds using the isolated
test app. Both SwinIR and Real-ESRGAN produced 128×128 outputs from generated
64×64 inputs on the laptop GTX 1650 in separate CUDA smoke tests.
