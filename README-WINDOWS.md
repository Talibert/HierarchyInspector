# Guia de Uso no Windows (`jhier`)

## Pré-requisitos
- **Java 17+** instalado (`java -version`).
- O arquivo `jhier.jar` gerado em `target\jhier.jar` (para gerar: `mvn clean package`).

---

## Opção 1 — Configurar o comando `jhier` no PowerShell (Recomendada)

No Windows, o equivalente ao `~/.zshrc` para o PowerShell é o arquivo `$PROFILE`.

1. Abra o **PowerShell** e crie o arquivo de perfil se ele ainda não existir:

```powershell
if (!(Test-Path -Path $PROFILE)) {
    New-Item -ItemType File -Path $PROFILE -Force
}
```

2. Abra o arquivo de perfil no Bloco de Notas:

```powershell
notepad $PROFILE
```

3. Adicione a função abaixo (ajuste o caminho para onde você salvou o `jhier.jar`):

```powershell
function jhier {
    java -jar "C:\caminho\para\java-hierarchy-inspector\target\jhier.jar" @args
}
```

4. Salve, feche e recarregue o perfil:

```powershell
. $PROFILE
```

5. Teste:

```powershell
jhier --help
```

> **Se o PowerShell bloquear a execução de scripts**, habilite para o seu usuário com:
> ```powershell
> Set-ExecutionPolicy -Scope CurrentUser RemoteSigned
> ```

---

## Opção 2 — Criar um `jhier.bat` no `PATH` (funciona no CMD e no PowerShell)

1. Crie uma pasta, por exemplo `C:\tools\bin`, e salve lá um arquivo chamado `jhier.bat` com este conteúdo:

```bat
@echo off
java -jar "C:\caminho\para\java-hierarchy-inspector\target\jhier.jar" %*
```

2. Adicione `C:\tools\bin` às **Variáveis de Ambiente** do Windows (`PATH` do usuário).
3. Abra um novo terminal (CMD ou PowerShell) e rode `jhier --help`.

---

## Opção 3 — Usar sem configurar nada

```powershell
java -jar "C:\caminho\para\java-hierarchy-inspector\target\jhier.jar" --root MinhaInterface --open
```

---

## Como usar em qualquer projeto Java

1. Entre na **raiz** do projeto Java e compile-o:

```powershell
cd C:\caminho\do\seu-projeto
mvn compile
# ou, se for Gradle:
# .\gradlew.bat classes
```

2. Liste as hierarquias disponíveis:

```powershell
jhier --list
```

3. Gere e abra o relatório HTML no navegador padrão:

```powershell
jhier --root MinhaInterface --open
```

O arquivo será salvo automaticamente em `jhier-reports\hierarchy-MinhaInterface.html`.
