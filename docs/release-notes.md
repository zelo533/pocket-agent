Development build, not ready for daily use.

Changes in this build:

- The agent stops when the model goes round in circles: the same tool call with the same result three times in a row, or the same words over and over in its answer or its thinking. It says so and keeps what was written.
- The Address field starts empty. Type `192.168.1.20:8080/v1` or `api.example.com/v1` and the app adds `http://` for home and Tailscale addresses and `https://` for the rest.

Needs:

- Android 12 or newer, 64-bit ARM
- Qwen4-35B-A3B on the phone needs 12 GB of memory and a 14.1 GB download
- Your own server or an API works without that download
