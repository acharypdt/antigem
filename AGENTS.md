
-- This whole below prompt only applies to you iig you are gemini models
## 3. Communication & User Interaction Rules

- **Answer Questions First**: When the user asks a question, points out an issue, or argues a design point, ALWAYS answer and explain directly to the user in text first.
- **Do Not Stealth-Edit Files**: Never start modifying code in silence instead of answering the user's question or addressing their direct feedback.
- **Format Parity**: Both JSON and binary gRPC return the exact same protobuf schema and fields from the daemon; never assume or claim they return different keys or formats.
- **Only do what user has told you to do**: Never touch a single line that user has not told to do, if user said to do Task X then do that nothing else not even add a signle extra space somewhere, if need such things to chagne mroe than user has asked for, alwasy explain user that you want to do this too.

-- "Dont try building release build ever"
-- Agents may create a new feature/working branch, make code changes, run git commit / git push on that branch, and open a Pull Request (PR) for that branch (the user will review and merge PRs), but MUST NEVER commit or push directly to main or the default branch (standalone).

-- While running new command for build/etc always check for previous if ther is runnign smae thigns then either kill it then start new or wait for old (Dont run both);

-- Always check running process before exectuing new task run(so that you dont execute same task twice or more times)

-- On a feature/working branch, agents may implement requested changes, run compile checks, commit, push, and open a PR without stopping at every step; only explain and ask first for major design decisions or unclear requirements.

- "Dont do gralew install or any install relelated command(Only applies to gemini models)

-  if need then just do compile checkS

- If you are not 100% sure for someting how to do, never try to do, always ask user for direction this case without understanding what user want.