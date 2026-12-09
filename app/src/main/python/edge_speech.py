"""Synthesize a bounded utterance using the Edge Read Aloud client."""

import asyncio
from contextlib import suppress
import ssl

import aiohttp
import edge_tts


MAX_AUDIO_BYTES = 1_000_000
DEADLINE_SECONDS = 12


async def _collect(text, voice):
    request = edge_tts.Communicate(text, voice, connect_timeout=5, receive_timeout=7)
    audio = bytearray()
    async for chunk in request.stream():
        if chunk["type"] == "audio":
            if len(audio) + len(chunk["data"]) > MAX_AUDIO_BYTES:
                raise RuntimeError("prism-edge:payload_limit")
            audio.extend(chunk["data"])
    if not audio:
        raise RuntimeError("prism-edge:empty_audio")
    return bytes(audio)


async def _run(text, voice, cancellation):
    if cancellation.isCanceled():
        return None
    task = asyncio.create_task(_collect(text, voice))
    loop = asyncio.get_running_loop()
    deadline = loop.time() + DEADLINE_SECONDS
    try:
        while not task.done():
            if cancellation.isCanceled():
                return None
            remaining = deadline - loop.time()
            if remaining <= 0:
                raise TimeoutError
            await asyncio.wait((task,), timeout=min(.08, remaining))
        return await task
    finally:
        if not task.done():
            task.cancel()
            with suppress(asyncio.CancelledError):
                await task


def synthesize(text, voice, cancellation):
    try:
        return asyncio.run(_run(text, voice, cancellation))
    except aiohttp.ClientConnectorDNSError:
        raise RuntimeError("prism-edge:dns") from None
    except (aiohttp.ClientSSLError, ssl.SSLError):
        raise RuntimeError("prism-edge:tls") from None
    except TimeoutError:
        raise RuntimeError("prism-edge:timeout") from None
    except aiohttp.ClientResponseError as error:
        raise RuntimeError(f"prism-edge:http_{error.status}") from None
    except edge_tts.exceptions.NoAudioReceived:
        raise RuntimeError("prism-edge:empty_audio") from None
    except (aiohttp.ClientError, OSError, edge_tts.exceptions.EdgeTTSException):
        raise RuntimeError("prism-edge:transport") from None
