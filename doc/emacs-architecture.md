# Emacs Architecture

```mermaid
graph TB
    subgraph UserLayer["User Layer"]
        Human[Human / User]
    end

    subgraph InterfaceLayer["Interface Layer"]
        Keys[Keybindings]
        Minibuf[Minibuffer]
        MX[M-x Command]
        Hooks[Hooks / Advice]
    end

    subgraph ElispRuntime["Elisp Runtime"]
        Eval[Eval / REPL]
        Defun[defun / defvar / defmacro]
        ByteComp[Byte Compiler]
        LoadPath[Load Path / require / autoload]
    end

    subgraph CoreAbstractions["Core Abstractions"]
        Buffer["Buffer -- everything is a buffer --"]
        Mode[Major Mode + Minor Modes]
        Keymap[Keymap Chain]
        BufLocal[Buffer-Local Variables]
        TextProps[Text Properties / Overlays]
    end

    subgraph BuiltinPkgs["Built-in Packages"]
        Dired["dired -- file manager"]
        OrgMode["org-mode -- notes/todo"]
        VcMagit["vc / magit -- version control"]
        Shell["shell / eshell -- terminal"]
        Info["info -- documentation"]
        Gnus["gnus / mu4e -- email"]
    end

    subgraph UserPkgs["User Packages"]
        UserPkg1[user package A]
        UserPkg2[user package B]
        UserPkg3[...]
    end

    subgraph CCore["C Core"]
        Redisplay[Redisplay Engine]
        GC[GC / Memory]
        IO[File I/O / Process I/O]
        Primitives["C Primitives -- subrp functions"]
    end

    Human --> Keys
    Human --> Minibuf
    Human --> MX

    Keys --> Keymap
    Keymap --> Eval
    Minibuf --> Eval
    MX --> Eval

    Eval --> Defun
    Eval --> LoadPath
    Defun --> Buffer
    Defun --> Mode
    Defun --> Keymap
    Defun --> BufLocal
    Defun --> TextProps
    ByteComp --> Eval
    LoadPath --> BuiltinPkgs
    LoadPath --> UserPkgs
    Hooks --> Eval

    Mode --> Buffer
    BufLocal --> Buffer
    TextProps --> Buffer

    BuiltinPkgs --> CoreAbstractions
    UserPkgs --> CoreAbstractions

    Eval --> Primitives
    Buffer --> Redisplay
    Primitives --> GC
    Primitives --> IO
    Redisplay --> IO
```

```mermaid
graph LR
    subgraph Insight["The Key Insight"]
        direction TB
        A["Everything is a Buffer"] --> B["Every Buffer has a Mode"]
        B --> C["Every Mode is Elisp"]
        C --> D["Every Elisp function is redefinable"]
        D --> E["Therefore: everything is redefinable"]
    end
```

```mermaid
graph TB
    subgraph ExtModel["Extension Model"]
        direction LR

        User2[User] -->|"writes .emacs.d"| Init[init.el]
        Init -->|"require / use-package"| Pkg[Packages from MELPA / ELPA]
        Init -->|"defun / advice-add"| Custom[Custom Functions]
        Pkg --> RT2[Elisp Runtime]
        Custom --> RT2

        RT2 -->|"same primitives as built-in"| CoreAbs2[Core Abstractions]

        style RT2 fill:#f9f,stroke:#333
    end
```
