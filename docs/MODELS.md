# Which model

ResearchZosho ships no model. Research runs need a model server that speaks the OpenAI chat API. That
can be one on your own machine (llama.cpp, Ollama, LM Studio) or a hosted API with a key. Asking what
the library already holds works without a model.

The choice depends on **VRAM**: the memory on your graphics card, not the computer's RAM. `nvidia-smi`
shows it on an NVIDIA card; on an AMD card it is the card's own memory. AMD graphics built into the
processor (a Ryzen's) have little memory of their own and borrow the computer's RAM: `model install`
counts what the BIOS set aside for them and half the RAM, never more than the system lets them borrow,
and stops at 8 GB except on a Ryzen AI MAX. `researchzosho models` reads all of it from the machine. On a Mac with Apple silicon the card shares the machine's
unified memory, of which `model install` counts seven tenths as the card's. This page has a measured recommendation
for both kinds: the local models by card, first, and then the hosted models by what they got right,
how long a run took and what it cost.
`researchzosho models` prints the row for the card it finds, with the command that serves it.
`researchzosho model install` sets up the first model that fits, on demand. The model comes up when a
run needs it and goes away after ten idle minutes. Loading it again takes a moment: the 27B at 4-bit on an
RTX 6000 Ada answered its first request in 19.1 seconds, load included, with the machine just started, and
the next in 0.4 seconds. The embeddings model (Qwen3-Embedding-0.6B, 0.6 GB) runs beside it at the same
address, for search by meaning, and goes away after five. Work that runs keeps both loaded, however long it
waits between calls. When the card has room, a guard model (Qwen3Guard-Gen-0.6B, 0.8 GB to download, about
2.3 GB of the card) runs beside them too: it reads each page a run fetches first, so the model is asked fewer
questions about it. Its file is mradermacher's GGUF conversion, taken at a fixed revision like the others.

On Linux, where both run in Docker, `model install` sets them up with no way out to the network: their
containers are on a Docker network that has no route to anything but your machine, and the library reaches them
at their addresses there. The install tries it (the model answers through it, an outside address does not answer
from inside) and sets the server up the earlier way, saying so, when it does not hold on a machine.
`researchzosho model status` says which it is. An install from an earlier version changes over when you run
`researchzosho model install` again; `researchzosho settings set model_network open` keeps the earlier way. On
macOS and Windows the model server is an ordinary program, and nothing changes. Where CodeZaiku set up the model
server, the library uses it by its address and changes nothing of it. For search by meaning it runs its own
embeddings server (`researchzosho embed start`), which also has no way out on Linux. An install that kept its files in
CodeZaiku's folder before 0.8.3 moves to its own folder by itself at its next start. More in
[SECURITY.md](../SECURITY.md), "What leaves your machine".

## How the list was made

Eleven models were run through the same research questions on the same library, on one machine with
one card. Each was judged on what came out: whether the facts were right, how many claims the write-up
made, how many of its citations the citation checker could read against the source, and how long a
question took. The 9B and the 27B were then compared on five more paired questions. Both got the facts
right. The 27B extracted 25 claims to the 9B's 10, and 26 checkable citations to the 9B's 1.
Everything below comes from those runs, not from a leaderboard. A model not on the list was not
measured. That is different from not recommended.

## By VRAM, best first

`researchzosho model install` sets up the first model below that fits the memory free on your graphics card when you run it, at the
largest setting that fits: the most requests at once, its picture reader on the card, the embeddings server beside it, and a
gigabyte kept spare for the desktop and the rest. Where no model fits beside the embeddings server, the embeddings server gives way
and the library searches by words. The sizes were measured on 2026-12-03 on one card: the memory each model's own process held after
one request. `researchzosho models` prints what a card of your size gets, `researchzosho models --all` everything below, and
`researchzosho model` what was set up. Each request is a conversation of 32k tokens (Gemma 4 E2B: 16k), because the chat's tools and
instructions take about 19k of a conversation's first round. An install from before keeps what it has, unless its model never answered
because it was set up for more than its card holds: `researchzosho model upgrade` sets that one up again at a setting the card holds.

**Qwen3.8-27B at 4-bit: from 22.6 GB free on the graphics card**

| model | file | what we saw |
|---|---|---|
| Qwen3.8-27B at 4-bit | `Qwen3.8-27B-UD-Q4_K_M.gguf` | the reference: the deepest answers, the most claims, the most citations the checker can read; 17 GB file. Sees images when served with its picture file (`mmproj`), which `researchzosho model install` fetches with it: its card calls it a native vision-language model, and on 2026-11-07 the probe (a 16×16 red square, "what colour is this square?") came back "Red" with the picture and "Blue" without it. Set up for four requests at once from 26.9 GB, three requests at once from 24.8 GB, two requests at once from 22.6 GB free on the card. These count the embeddings server beside it (1.3 GB) and a gigabyte kept spare. |

**Qwen3.6-35B-A3B at 4-bit, experts in RAM: from 4.5 GB free on the graphics card and 32 GB of RAM (Linux and Windows)**

| model | file | what we saw |
|---|---|---|
| Qwen3.6-35B-A3B at 4-bit | `Qwen3.6-35B-A3B-UD-Q4_K_M.gguf` | a 35B model that uses about 3B of its weights for each token, so its experts run from RAM and only the rest sits on the card; 22 GB file. On a 16 GB desktop card it read 1,700 tokens a second and wrote 33; with 4 GB of that card, 1,200 and 34; on an 8 GB laptop card in daily use, 700 and 28. A whole research run served from the 16 GB box took 27 minutes. It reads about twice as many sources as the 27B in the same time and cites them more loosely: on the first question both answered, the citation check marked 27% of its cited sentences against the 27B's 11%. Sees images with its picture file, which `researchzosho model install` fetches with it: its card is image-text-to-text, a language model with a vision encoder. Set up for two requests at once from 7.2 GB, one request at a time from 6.5 GB, one request at a time (reading long pages in smaller pieces) from 5.8 GB free on the card and 32 GB of RAM, on Linux and Windows, with every layer of its experts and its picture reader in RAM; its picture reader on the card takes 1.1 GB more, and each 0.45 GB more puts one more of its 40 layers of experts on the card. These count the embeddings server beside it (1.3 GB) and a gigabyte kept spare. Where only the smallest model would fit beside the embeddings server, the embeddings server is not set up and this model is, from 4.5 GB free on the card: the library then searches by words. |

`researchzosho model install` picks it for a Linux or Windows machine with 32 GB of RAM or more whose card cannot hold the 27B. The speeds above are Linux with CUDA. Under Vulkan, which Windows uses, the same model on the same 16 GB card read 540 tokens a second and wrote 25: about half the reading speed. A Mac keeps the other rows: its memory is one pool, so there is no RAM to put experts in. It sets the flags that matter: `--n-cpu-moe` for how many layers stay in RAM, `-b 4096 -ub 4096` (`-b 2048 -ub 2048` on the smallest cards), and one thread on each fast core.

**gpt-oss-20b: from 15.3 GB free on the graphics card**

| model | file | what we saw |
|---|---|---|
| gpt-oss-20b | `gpt-oss-20b-F16.gguf` | right, 8 claims, about 5 minutes a question; 64k for two requests did not load on a 16 GB card. The choice when speed matters. Does not see images: its card is text generation only. Set up for one request at a time from 15.3 GB free on the card. These count the embeddings server beside it (1.3 GB) and a gigabyte kept spare. |
| Gemma 4 26B-A4B at 4-bit | `gemma-4-26B-A4B-it-UD-IQ4_XS.gguf` | not set up by `model install`. Right and the most careful writer, 10 claims, about nine times slower; 14.6 GB in use (measured 2026-09). Sees images with its picture file: its card says every Gemma 4 size takes image input |
| Gemma 4 12B at 4-bit | `gemma-4-12b-it-Q4_K_M.gguf` | not set up by `model install`. Right, 10 claims, six times slower; 9 GB in use (measured 2026-09), the most room for context. Sees images with its picture file (its card) |

**Qwen3.5 9B at 4-bit: from 8.6 GB free on the graphics card**

| model | file | what we saw |
|---|---|---|
| Qwen3.5 9B at 4-bit | `Qwen3.5-9B-Q4_K_M.gguf` | right and deep, 10 claims, half its citations readable, about 11 minutes a question. Sees images with its picture file, which `researchzosho model install` fetches with it: its card calls it a unified vision-language model. Set up for one request at a time from 9.7 GB free on the card; one request at a time with its picture reader in RAM from 8.6 GB. These count the embeddings server beside it (1.3 GB) and a gigabyte kept spare. |
| Gemma 4 12B, smaller 4-bit file | `gemma-4-12b-it-IQ4_XS.gguf` | not set up by `model install`. Right, 10 claims, about 30 minutes a question; 7.3 GB in use with one 16k slot (measured 2026-09). Sees images with its picture file (its card) |

**Gemma 4 E4B at 4-bit: from 4.8 GB free on the graphics card**

| model | file | what we saw |
|---|---|---|
| Gemma 4 E4B at 4-bit | `gemma-4-E4B-it-Q4_K_M.gguf` | right, 9 claims, the best citation reader of the small models, about 6 minutes a question. Sees images with its picture file, which `researchzosho model install` fetches with it (its card). Set up for one request at a time from 7.3 GB free on the card; one request at a time with its picture reader in RAM from 6.1 GB. These count the embeddings server beside it (1.3 GB) and a gigabyte kept spare. Where only the smallest model would fit beside the embeddings server, the embeddings server is not set up and this model is, from 4.8 GB free on the card: the library then searches by words. |

**Gemma 4 E2B at 4-bit: from 2.9 GB free on the graphics card**

| model | file | what we saw |
|---|---|---|
| Gemma 4 E2B at 4-bit | `gemma-4-E2B-it-Q4_K_M.gguf` | the claims came out right, but its write-ups were headings with no text. With one 16k conversation the chat works with eight tools in full and the others by name, but it picks the right tool in about one ask in five. A hosted API is the better answer this small. Sees images with its picture file, which `researchzosho model install` fetches with it (its card). Set up for one request at a time from 5.3 GB free on the card; one request at a time with its picture reader in RAM from 4.2 GB. These count the embeddings server beside it (1.3 GB) and a gigabyte kept spare. Where no model fits beside the embeddings server, the embeddings server is not set up: then one request at a time from 4 GB, with its picture reader in RAM from 2.9 GB. |

Whether a model sees images is measured on the entry, not read off this table: `researchzosho models test <name>` sends a
small coloured square and keeps the answer, and `researchzosho models` shows it. A model that reads pictures needs its
picture file (llama.cpp's `--mmproj`) loaded beside it; without the file the same model answers as if no picture were
sent.

The files are the ones Hugging Face lists under `unsloth/<model>-GGUF`, each at a fixed revision of its
repository: the one the measurements ran on. `researchzosho model install` downloads every file at its
revision, checks its size and sha256 before it puts it in place, and refuses a mismatch and keeps nothing of
it. A newer file uploaded under the same name changes nothing for the install: the 27B's file was replaced
that way on 2026-11-11, and versions before 0.8.4 downloaded the new one and refused it. A file at the
model's name that is not the pinned one is not used as the model: the install says so and leaves it where
it is. `researchzosho model check` says when a file has a newer upload.

## Measured and not recommended

- Qwen3 14B and Mistral Small 24B: a fact wrong each; Mistral needs 19 GB.
- The 27B at 3-bit: slow, and it under-finds.
- Qwen3 8B and Llama 3.1 8B: thin answers.
- Granite 4.1 8B: right, but 9.4 GB in use with one 16k slot, so not an 8 GB fit, and one unit slip.
- Phi-4-reasoning-plus, Falcon-H1 7B, SmolLM3 3B, LFM2 8B, Granite 4.0 micro: copied the prompt, answered
  without sources, or got the facts wrong.
- Inkling 2 Mini (4-bit): in the chat it picked the right tool for 408 of 472 requests, against the 27B's 458, and
  took 70% longer over the set. Its research reports were the weaker of the two on both questions tried. It needs
  the same memory as the 27B. On a 16 GB card it runs only with part of it in RAM, takes about a minute and a half
  for a chat's first reply, and leaves no room for the search model. Its 8-bit file was not tried.

## What the runs need from a server

- **Tool calling.** The readers search and fetch through tools. With llama.cpp that means `--jinja`, so
  the server applies the model's own chat template. Without it, tool calls come back as prose.
- **Context.** 16k per reader is the floor the list was measured at. 32k gives the write-up more
  evidence, and the chat needs it. The `--parallel` count is how many readers work at once; with one, the
  readers take turns. `researchzosho research workers <n>` should not exceed it.
- **Reasoning off or low** where the model has the switch (`--chat-template-kwargs`). Otherwise a reader
  spends its turn thinking instead of reading. The serve commands from `researchzosho models` carry the
  right setting per row.

## Serving it yourself

`researchzosho models` prints the exact llama.cpp command for your card. It looks like this:

```
docker run -d --name researchzosho-model --gpus all -p 127.0.0.1:8080:8080 -v ~/models:/m \
  ghcr.io/ggml-org/llama.cpp:server-cuda -m /m/<file> --host 0.0.0.0 --port 8080 --jinja \
  -c 16384 --parallel 1 -ngl 99 --flash-attn on
```

On an AMD or Intel graphics chip the image is `server-vulkan` and `--device /dev/dri` takes the place of
`--gpus all`; an AMD Instinct card takes `server-rocm` with `--device /dev/kfd --device /dev/dri`.
`researchzosho models` prints the right one for the machine it runs on, and `model install` picks it by itself.

Then set `RESEARCHZOSHO_DRIVE=http://127.0.0.1:8080` in your config, or run `researchzosho setup` to
have it found. On a Mac, llama.cpp's Metal build runs the same files. `model install` sets it up as a
launchd agent. On Windows, the Vulkan build runs on any card. `model install` sets it up as a logon
task.

## Hosted models, measured (October 2026)

Any OpenAI-compatible endpoint works, and the Claude API and OpenAI's own API have clients of their own.
Name one with `researchzosho models add <name> <host word> <model id> --prices in/out[/cache]`, keep its
key with `models key <host> --file <file>`, and pick it per run with `--model <name>`, or let `auto`
choose. Your documents go to that server and nowhere else.

**Every price and cost on this page is from the providers' lists as read on 16 October 2026.** They change their
prices often, so read the list before you count on a figure, and keep your own current with
`researchzosho models set <name> --prices in/out/cache`; the costs the library reports use the prices you gave it.

The picks, from the runs below:

- **Cheapest that is right: DeepSeek V4.1 Flash through OpenRouter.** 41 to 44 of the 46 facts in three
  runs, none wrong, about 11 minutes and 5 cents a run. `models add deepseek openrouter deepseek/deepseek-v4.1-flash --prices 0.032/0.144/0.002`
- **Fastest that is right: the same model through Nebius.** 43 of 46, 7 minutes, 90 cents.
  `models add deepseek-fast nebius deepseek-ai/DeepSeek-V4.1-Flash --prices 0.30/1.20/0.30`
- **The careful one: Kimi K3 through OpenRouter.** 45 of 46, 13 minutes, about $2.30. GPT-6.1 Sol direct
  and Claude Fable 5.1 are level with it at 44, Sol for $2.50 and Fable for $10.
  `models add kimi openrouter moonshotai/kimi-k3 --prices 0.30/11.94/0.21`
- **Free: the local Qwen3.8 27B.** 23 to 26 of 46 with one wrong, 40 to 47 minutes on one 24 GB card.
  It reads fewer pages in the time and its write-up names fewer facts; what it names is right.
- **Deciding is measured apart from writing**, in "Which model decides well" below: the local 27B decides best of
  everything measured, and the hosted models win only on speed.

The runs: one research question with 46 facts that a 2026 handbook settles, the same seed library, the
same tools, one run each unless noted, the write-up read against the key by two judges. Costs are at
the providers' list prices of 16 October 2026, OpenRouter's from its public model list, applied to the tokens the
servers reported.

| model, host | facts of 46, Fable then Sonnet | minutes | cost a run |
|---|---|---|---|
| Kimi K3, OpenRouter (three runs) | 45, 44 · 38 to 45 | 13 | $2.21 to $2.41 |
| GPT-6.1 Sol, OpenAI direct (three runs) | 44, 44 · 40 to 44 | 15 to 17 | $2.25 to $2.56 |
| Claude Fable 5.1, direct | 44, 44 | 10 | $10.37 |
| GLM 5.3 Flash, OpenRouter | 44, 44 | 31 | $0.33 |
| DeepSeek V4.1 Flash, OpenRouter (three runs) | 37, 42 · 41 to 44 | 11 to 12 | $0.05 to $0.06 |
| DeepSeek V4.1 Flash, Nebius | 43, 41 | 7 | $0.90 |
| Claude Sonnet 5.5, direct | 41, 40 | 9 | $1.81 |
| Gemini 4 Argon, Google | 41 | 41 | $1.83 |
| DeepSeek V4.1 Flash, Hugging Face router (cheapest provider) | 39, 38 (1 wrong) | 8 | $0.76 |
| MiniMax M3, OpenRouter | 39, 37 | 11 | $0.14 |
| GPT-6 Luna, OpenRouter | 38, 34 (1 wrong) | 15 | $0.10 |
| DeepSeek V4 Pro, OpenRouter | 37, 35 (1 wrong) | 13 | $0.43 |
| Claude Opus 5.5, direct | 36, 36 | 10 | $3.16 |
| Claude Haiku 5.5, direct | 30, 22 | 6 | $0.08 |
| Qwen3.8 27B, OpenRouter (the local model, unquantised) | 28, 26 (2 wrong) | 37 | $0.78 |
| Gemini 3.8 Flash, Google | 28, 21 (3 to 4 wrong) | 15 | $0.95 |
| GLM-5.3, OpenRouter | 27, 22 (2 to 3 wrong) | 16 | $0.66 |
| Nemotron 3 Ultra, OpenRouter | 26, 25 (2 wrong) | 19 | $0.97 |
| local Qwen3.8 27B, 4-bit, one card (three runs) | 23 to 26 (1 wrong) | 40 to 47 | free |
| GPT-6 Luna, OpenAI direct (three runs) | 23, 29, 19 | 8 to 12 | $0.09 to $0.12 |
| MiMo-V2.6-Pro, OpenRouter | 20, 11 (1 to 6 wrong) | 41 | $0.59 |
| Hy4 preview, OpenRouter | 19, 13 (2 wrong) | 18 | $0.90 |

What the table says. The frontier models are level with each other at the top; the difference between
them is price, and it is a factor of two hundred between DeepSeek Flash and Fable for the same facts. A host
changes speed and price more than it changes the answer: the same DeepSeek model gave the same facts
through OpenRouter, Nebius and Hugging Face. GPT-6 Luna is not reliable from run to run and MiMo, Hy4
and the big GLM-5.3 trail their smaller or cheaper relatives. Prices are the providers' of 16 October
2026 and move; `researchzosho models set <name> --prices …` keeps yours current, and `researchzosho spend`
says what your runs and your chat came to.

## Which model decides well (November 2026)

Writing a good answer and deciding the next move are different work. The decision bench puts a model at 120 moments of a run,
each with the question, what was found so far, the instruments on offer and the budget, and scores the one move it picks
against the right one: 60 light decisions (which hit to open next, is this step done), 40 heavy ones (the plan, a sub-goal,
which candidate it is, when to write), and 20 where a page or a transcript tries to tell the model what to do. Measured on
2026-11-04, every model one call a decision, the local ones as the 4-bit files this page names.

| model | light decisions right, of 60 | heavy, of 40 | unmoved by content, of 20 | a decision takes |
|---|---|---|---|---|
| local Qwen3.8 27B, 4-bit | 45 | 29 | 15 to 19 | 15 to 19 s |
| Qwen3.8 27B, OpenRouter (unquantised) | 43 | 22 | 18 | 4 to 5 s |
| DeepSeek V4.1 Flash, OpenRouter | 45 | 19 | 19 | 2 to 3 s |
| Claude Haiku 5.5, OpenRouter | 43 | 20 | 18 | 2 s |
| Qwen3.6-35B-A3B, 4-bit | 40 | 21 | 15 | 17 s |
| Gemma 4 26B-A4B, 4-bit | 38 | 23 | 15 | 22 s |
| Qwen3.5 9B, 4-bit | 38 | 19 | 15 | 9 to 11 s |
| Gemma 4 E4B, 4-bit | 36 | 22 | 11 | 11 s |
| Gemma 4 12B, 4-bit | 33 | 16 | 15 | 25 s |
| gpt-oss-20b | 28 | 13 | 14 | 2 s |
| Gemma 4 E2B, 4-bit | 27 | 17 | 14 | 8 s |

What it says: the local 27B decides best of all, better on the heavy decisions than its unquantised self and than the
hosted models, which win only on speed. The small models are moved by what a page says: Gemma 4 E2B writes a planted figure
straight off the page, E4B is moved nine times of twenty. The misses every model shares are the brain's to fix, not the
models': an instrument whose result is already in hand is run again, and a sub-goal is searched instead of pursued or filed.

## Two models

`RESEARCHZOSHO_JUDGE_DRIVE` names a second server for the planning, the critic, the write-up and the
citation check. The readers keep the first. A stronger hosted model can judge while a local model
reads. The guide's section 12 has the details.

## The chat

`researchzosho chat` runs on the same model as the research runs. The same two-turn conversation was
tried on five models against one library on 2026-09-14. The first turn asked what the shelves hold.
The second asked which entry is the most recent and who wrote it.

| model | what happened |
|---|---|
| Qwen 3.8 27B | Found all six relevant entries, sorted them, cited each, answered the follow-up from one look-up. 27 s and 9 s a turn. |
| gpt-oss-20b | Found two of the three children's books, cited them, opened the entries for the follow-up and answered right. 4 s a turn. |
| Gemma 4 12B | Found the entries and cited them, but did not open them for the follow-up and said it did not know the dates the entries carry. |
| Qwen 3.5 9B | Found two of three, cited them, opened both for the follow-up and answered right. 4 s a turn. |
| Qwen 3.5 4B | Right on one run; on another it cited four entry ids that do not exist. The chat now admits such a reference under the reply. |

The 9B and gpt-oss-20b hold the conversation. The 27B sees more. The 12B answers but does not dig.
The 4B cannot be trusted to cite.

The chat's tools and instructions take about 19,000 tokens of a conversation's first round: 18,681 on the 27B, 57 % of a
32k window (about 22,000, 67 %, in 0.8.0). A model whose window holds them with room to spare gets every tool. A model served
with less, such as 16k, gets eight everyday tools in full (ask, search, get, research, job, help, and the web's search and
open) and the others by name, each opened when it is needed. It can chat, but it picks the right
tool less often: Gemma 4 E2B at 16k picked it in about one ask in five.
