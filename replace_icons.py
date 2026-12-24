import os
from PIL import Image

src_ico = "ico.png"
if not os.path.exists(src_ico):
    print("Error: ico.png not found in root!")
    exit(1)

img = Image.open(src_ico).convert("RGBA")

# Adaptive icon: 78 dp artwork centered on a transparent 108 dp layer.
densities = {
    "mipmap-mdpi": 1,
    "mipmap-hdpi": 1.5,
    "mipmap-xhdpi": 2,
    "mipmap-xxhdpi": 3,
    "mipmap-xxxhdpi": 4
}

res_dir = "app/src/main/res"

for folder, scale in densities.items():
    target_folder = os.path.join(res_dir, folder)
    os.makedirs(target_folder, exist_ok=True)
    layer = int(108 * scale)
    size = int(78 * scale)
    offset = (layer - size) // 2
    foreground = Image.new("RGBA", (layer, layer))
    foreground.paste(img.resize((size, size), Image.Resampling.LANCZOS), (offset, offset))
    foreground.save(os.path.join(target_folder, "ic_launcher_foreground.webp"),
                    lossless=True, method=6, exact=True)
    print(f"Generated {layer}x{layer} icon for {folder}")

print("All launcher icons successfully replaced with ico.png!")
