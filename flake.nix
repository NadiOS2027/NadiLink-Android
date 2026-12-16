{
  description = "Link to Nadi OS (连接到 Nadi OS) Android companion & Rust-JNI engine dev environment";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";
  };

  outputs = { self, nixpkgs }:
    let
      system = "x86_64-linux";
      pkgs = import nixpkgs {
        inherit system;
        config = {
          allowUnfree = true;
          android_sdk.accept_license = true;
        };
      };

      androidComposition = pkgs.androidenv.composeAndroidPackages {
        platformVersions = [ "37" "36" ];
        buildToolsVersions = [ "37.0.0" "36.0.0" ];
        includeNDK = true;
        ndkVersions = [ "27.2.12479018" ];
      };

      androidSdk = androidComposition.androidsdk;
      sdkRoot = "${androidSdk}/libexec/android-sdk";
      ndkRoot = "${sdkRoot}/ndk/27.2.12479018";
    in {
      devShells.${system}.default = pkgs.mkShell {
        packages = [
          pkgs.jdk21
          pkgs.gradle
          pkgs.rustup
          pkgs.cargo-ndk
          pkgs.android-tools
          pkgs.pkg-config
          androidSdk
        ];

        JAVA_HOME = "${pkgs.jdk21}";
        ANDROID_HOME = sdkRoot;
        ANDROID_SDK_ROOT = sdkRoot;
        ANDROID_NDK_HOME = ndkRoot;
        ANDROID_NDK_ROOT = ndkRoot;
        GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${sdkRoot}/build-tools/37.0.0/aapt2";

        shellHook = ''
          export PATH="${ndkRoot}/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH"
        '';
      };
    };
}
