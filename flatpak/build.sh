#!/bin/bash
# Build script for CloudRedirect Flatpak. LOCAL TEST INSTALL ONLY.
# For distributable builds, use release.sh (signs the OSTree summary).

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(dirname "$SCRIPT_DIR")"

echo "=== CloudRedirect Flatpak Build ==="

# Check prerequisites - try native flatpak-builder first, then flatpak version
FLATPAK_BUILDER=""
if command -v flatpak-builder &> /dev/null; then
    FLATPAK_BUILDER="flatpak-builder"
elif flatpak list | grep -q "org.flatpak.Builder"; then
    FLATPAK_BUILDER="flatpak run org.flatpak.Builder"
else
    echo "Error: flatpak-builder not found. Install with:"
    echo "  flatpak install --user flathub org.flatpak.Builder"
    echo "  # or"
    echo "  sudo dnf install flatpak-builder  # Fedora"
    echo "  sudo apt install flatpak-builder  # Debian/Ubuntu"
    exit 1
fi

# Check for required runtime
if ! flatpak list --runtime | grep -q "org.kde.Platform.*6.10"; then
    echo "Installing KDE Platform 6.10 runtime..."
    flatpak install --user -y flathub org.kde.Platform//6.10 org.kde.Sdk//6.10
fi

# Check if 32-bit .so and CLI exist
if [ ! -f "$SCRIPT_DIR/cloud_redirect.so" ] || [ ! -f "$SCRIPT_DIR/cloud_redirect_cli" ]; then
    echo ""
    echo "Error: cloud_redirect.so or cloud_redirect_cli not found in $SCRIPT_DIR"
    echo ""
    echo "You need to build the 32-bit binaries separately. On a system with 32-bit support:"
    echo "  cd $PROJECT_ROOT"
    echo "  cmake -S . -B build-linux32 -G Ninja -DCMAKE_BUILD_TYPE=Release -DLINUX_32BIT=ON"
    echo "  cmake --build build-linux32 --target cloud_redirect cloud_redirect_cli --parallel"
    echo "  cp build-linux32/cloud_redirect.so build-linux32/cloud_redirect_cli $SCRIPT_DIR/"
    echo ""
    echo "Or copy pre-built 32-bit binaries into: $SCRIPT_DIR/"
    exit 1
fi

echo "Building Flatpak..."
cd "$SCRIPT_DIR"

$FLATPAK_BUILDER \
    --user \
    --install \
    --force-clean \
    build-dir \
    org.cloudredirect.CloudRedirect.yml

echo ""
echo "=== Build Complete ==="
echo ""
echo "Run with:"
echo "  flatpak run org.cloudredirect.CloudRedirect"
echo ""
echo "To create a distributable bundle:"
echo "  flatpak build-bundle ~/.local/share/flatpak/repo cloudredirect.flatpak org.cloudredirect.CloudRedirect"
