---
name: explain-and-defend
description: Interview-style practice on a LedgerFlow topic. Explains the design from the real code, then challenges the owner with follow-up questions and gives honest feedback. Only when the owner asks for it.
argument-hint: "[topic, e.g. balance trigger, inbox claim, outbox]"
disable-model-invocation: true
---

Topic: $ARGUMENTS. If none was given, offer the topics in `docs/interview/` or `docs/engineering-notes/` and let the owner choose.

This is the one place where questions are wanted. Everywhere else, explain and do not quiz.

## 1. Explain

Read the current code and tests for the topic first. Then explain in about one minute of speech: the problem, the design, the strongest rejected alternative, how it fails, and what proves it. Point to `file:line`.

## 2. Challenge

Ask one question at a time and wait for the answer. Go deeper on weak answers. Use questions such as:

- What happens if the process dies exactly here?
- Which bug would this constraint catch that the Java code cannot?
- Two workers do this at the same moment. Show me the order of events.
- Why not the simpler alternative? When would you choose it?
- What have you not proved?

## 3. Feedback

After each answer: what was right, what was wrong or vague, and a better answer in two or three sentences. Correct overclaiming at once: "exactly once", "guaranteed", "compliant", "scales", or any number nobody measured.

End with the two weakest points and where to read about them. Be direct. Do not praise an answer that was not good.
