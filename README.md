# BlindAssist 👁️🤖

O **BlindAssist** é uma aplicação Android desenhada como um assistente pessoal por voz para pessoas com deficiência visual. Integra LLMs multimodais via OpenRouter (Gemini), processamento de visão em tempo real (MediaPipe), Reconhecimento de Voz Offline (Vosk) e Leitura de Texto (ML Kit OCR).

## 🚀 Como Compilar e Rodar o Projeto

### Pré-requisitos
*   [Android Studio](https://developer.android.com/studio) (versão Iguana, Jellyfish, Koala ou superior).
*   Um dispositivo Android físico ou emulador com **API 29 (Android 10)** ou superior. 
    *   *(Nota: Para testar a câmara e as vibrações, é **altamente recomendado** usar um dispositivo físico).*
*   Uma chave de API do [OpenRouter](https://openrouter.ai/) (opcional na compilação, pode ser colocada dentro da app).

---

### Passo 1: Clonar o Repositório

No terminal, executa o seguinte comando para clonar o código para a tua máquina:
```bash
git clone https://github.com/Notles000/PC.git
cd PC/BlindAssist
```

### Passo 2: Configurar a Chave da API (OpenRouter)

Para o assistente ter acesso à inteligência artificial na nuvem, precisas de usar o OpenRouter (que faz a ponte para modelos como o Gemini 2.5). 
Tens duas opções para configurar a chave de API:

**Opção A: No código (Recomendado para desenvolvimento)**
1. Abre o projeto no Android Studio.
2. Na raiz do projeto, abre (ou cria) o ficheiro `local.properties`.
3. Adiciona a seguinte linha com a tua chave:
```properties
OPENROUTER_API_KEY=sk-or-v1-aqui-vai-a-tua-chave...
```
O Android Studio irá ler esta variável automaticamente quando compilar a app.

**Opção B: Diretamente na App**
Se não colocares a chave no `local.properties`, não faz mal. Quando abrires a app pela primeira vez no telemóvel, o ecrã inicial vai pedir-te para inserires a API Key manualmente.

### Passo 3: Abrir no Android Studio
1. Abre o Android Studio.
2. Clica em **Open** (ou File > Open).
3. Seleciona a pasta raiz `BlindAssist` (dentro da pasta PC).
4. Espera que o *Gradle Sync* termine (vai descarregar todas as dependências, como o CameraX, MediaPipe e Vosk).

### Passo 4: Compilar e Instalar
1. Conecta o teu telemóvel Android ao computador via USB ou Wi-Fi (certifica-te que a **Depuração USB** está ativada nas Opções de Programador).
2. Na barra de ferramentas superior do Android Studio, seleciona o teu dispositivo.
3. Clica no botão verde ▶️ **Run 'app'** (ou prime `Shift + F10`).
4. O Android Studio vai compilar o ficheiro APK e instalá-lo no telemóvel.

---

## 🛠️ Detalhes de Utilização e Permissões

Ao abrir o BlindAssist pela primeira vez, será pedido acesso a:
1. **Câmara:** Necessária para ver os objetos em frente e ler textos.
2. **Microfone:** Necessário para escutar os comandos de voz.
3. **Localização (Opcional):** Usada para contexto de navegação por GPS ("Onde é que eu estou?").

### Dica Inicial
* O assistente descarrega um pequeno modelo de voz offline (~30MB) da primeira vez que é executado para que a ativação da palavra "Lily" funcione sem internet e sem gastar muita bateria. Aguarda cerca de 1 minuto na primeira vez até ouvires "Sistema de voz offline ativado com sucesso".
* Depois disso, diz apenas **"Lily"** em voz alta, aguarda o som, e dá o comando (ex: *"O que está à minha frente?"*).
