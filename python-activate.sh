#!/usr/bin/env bash
source "$PWD/.venv/bin/activate"
export PATH="$HOME/.local/bin:$PATH"


# aider --openai-api-base http://localhost:12434/engines/v1 \
#       --openai-api-key not-needed \
#       --model openai/<your-docker-model-name>

# aider --openai-api-base http://localhost:11115/engines/v1 --openai-api-key not-needed --model openai/  --model openai/hf.co/mradermacher/DeepSeek-V4.1-Flash-1017-Distill-Qwen-9B-Abliterated-i1-GGUF:Q4_K_M
# 

# MODEL_ID=$(curl -s http://localhost:11115/engines/v1/models | python3 -c "import sys, json; print(json.load(sys.stdin)['data'][0]['id'])")
# echo "$MODEL_ID"
# aider \
#   --openai-api-base http://localhost:11115/engines/v1 \
#   --openai-api-key not-needed \
#   --no-show-model-warnings \
#   --model openai/huggingface.co/mradermacher/deepseek-v4.1-flash-1017-distill-qwen-9b-abliterated-i1-gguf:Q4_K_M


# PS C:\Users\Simon Phuong Ng> curl.exe -s http://127.0.0.1:11115/engines/v1/models
# {"object":"list","data":[]}
# PS C:\Users\Simon Phuong Ng>
# curl.exe -s http://127.0.0.1:11115/engines/v1/models `
#  -H "Content-Type: application/json" `
#   -d '{\"from\":\"hf.co/mradermacher/DeepSeek-V4.1-Flash-1017-Distill-Qwen-9B-Abliterated-i1-GGUF:Q4_K_M\"}'