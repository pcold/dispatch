package dev.pmcb.dispatch.github

import dev.pmcb.dispatch.Setting
import dev.pmcb.dispatch.process.Outcome
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainInOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlin.time.Instant

private val unreadable = listOf("", " \n", "null", "{}", "[{}]", "[", "<html>")

private fun listed(
    title: String = "x",
    branch: String = "other",
    number: Int = 7,
    state: String = "MERGED",
    fork: Boolean = false,
): String =
    """{"number":$number,"title":"$title","state":"$state","headRefName":"$branch","baseRefName":"main",""" +
        """"headRefOid":"$HEAD","isDraft":false,"isCrossRepository":$fork}"""

private fun List<String>.isRecent() = "sort:updated-desc" in this

private fun gitHub(recent: String? = "[]", older: String? = "[]") =
    FakeGitHub { words ->
        val output = if (words.isRecent()) recent else older
        if (output == null) Outcome(1, errors = "HTTP 502\n") else Outcome(0, output)
    }

private fun merged(title: String = "x", branch: String = "other") =
    gitHub(recent = "[${listed(title, branch)}]").reader().isMerged("ABC-12").known()

class GitHubReaderSpec : FunSpec({
    test("a merged pull request is found by its title") {
        merged(title = "ABC-12: x") shouldBe true
    }

    test("a title that only contains the ticket is another pull request") {
        listOf("ABC-121: x", "Revert ABC-12: x", "ABC-12 x", "abc-12: x", "").forEach {
            merged(title = it) shouldBe false
        }
    }

    test("a merged pull request is found by its branch in any case") {
        listOf("someone/abc-12-x", "someone/ABC-12-x", "a/b/abc-12-x").forEach { merged(branch = it) shouldBe true }
    }

    test("a branch that only contains the ticket is another pull request") {
        listOf("someone/abc-121-x", "someone/xabc-12-x", "abc-12-x", "someone/abc-12").forEach {
            merged(branch = it) shouldBe false
        }
    }

    test("a merged pull request counts although it comes from a fork") {
        val fork = "[${listed("ABC-12: x", fork = true)}]"
        gitHub(recent = fork).reader().isMerged("ABC-12").known() shouldBe true
        gitHub(older = fork).reader().isMerged("ABC-12").known() shouldBe true
    }

    test("an old merge is found by a search for the title and the branch") {
        val gitHub = gitHub(older = "[${listed("ABC-12: x")}]")
        val reader = gitHub.reader(Setting.BRANCH_PREFIX to "disp", Setting.BASE_BRANCH to "trunk")
        reader.isMerged("ABC-12").known() shouldBe true
        val (recent, older) = gitHub.calls
        recent.shouldContainInOrder("--state", "merged", "--base", "trunk", "--limit", "200")
        older.shouldContainInOrder("--state", "merged", "--base", "trunk", "--limit", "100")
        older.shouldContainInOrder("--search", """("ABC-12" OR head:disp/abc-12-)""")
    }

    test("a merge is known although the other request fails") {
        val found = "[${listed("ABC-12: x")}]"
        gitHub(recent = found, older = null).reader().isMerged("ABC-12").known() shouldBe true
        gitHub(recent = null, older = found).reader().isMerged("ABC-12").known() shouldBe true
    }

    test("a failed request is no answer to whether a ticket is merged") {
        gitHub(recent = null).reader().isMerged("ABC-12").missing() shouldBe "HTTP 502"
        gitHub(older = null).reader().isMerged("ABC-12").missing() shouldBe "HTTP 502"
        gitHub(recent = null, older = null).reader().isMerged("ABC-12").missing() shouldBe "HTTP 502"
    }

    test("an unreadable list is no answer") {
        unreadable.forEach { output ->
            gitHub(recent = output).reader().isMerged("ABC-12").missing()
            gitHub(older = output).reader().isMerged("ABC-12").missing()
            answering(output).reader().currentOf("dispatch/abc-1-x").missing()
            answering(output).reader().openPullRequests().missing()
        }
    }

    test("a reader asks once for the same list and a new one asks again") {
        val gitHub = gitHub()
        val reader = gitHub.reader()
        listOf("ABC-12", "ABC-13", "ABC-12").forEach { reader.isMerged(it) }
        gitHub.calls.count { it.isRecent() } shouldBe 1
        gitHub.calls shouldHaveSize 3
        gitHub.reader().isMerged("ABC-12")
        gitHub.calls.count { it.isRecent() } shouldBe 2
    }

    test("a reader asks again after a failed request") {
        val gitHub = failing()
        val reader = gitHub.reader()
        reader.openPullRequests().missing() shouldBe "HTTP 502: Bad Gateway"
        gitHub.answer = { Outcome(0, "[${listed(state = "OPEN")}]") }
        reader.openPullRequests().known() shouldHaveSize 1
    }

    test("a request that was killed is no answer") {
        FakeGitHub { Outcome(null) }.reader().openPullRequests().missing() shouldBe "gh gave no reason"
    }

    test("the open pull requests are those of the repository without forks") {
        val fork = listed(number = 8, state = "OPEN", fork = true)
        val gitHub = answering("[${listed(state = "OPEN")},$fork]")
        val open = PullRequestState.OPEN
        gitHub.reader().openPullRequests().known() shouldBe
            listOf(ListedPullRequest(7, "x", open, "other", "main", HEAD, isDraft = false, isFork = false))
        gitHub.calls.single().shouldContainInOrder("-R", "example-owner/example-repo")
        gitHub.calls.single().shouldContainInOrder("--state", "open", "--limit", "1000")
    }

    test("the unmerged pull requests of a ticket are found by their branch on every page") {
        val open = listed(branch = "dispatch/ABC-12-x", number = 1, state = "OPEN")
        val closed = listed(branch = "old/abc-12-x", number = 2, state = "CLOSED")
        val fork = listed(branch = "dispatch/abc-12-x", number = 3, state = "OPEN", fork = true)
        val other = listed(title = "ABC-12: x", branch = "dispatch/abc-121-x", number = 4, state = "OPEN")
        val titled = listed(title = "ABC-12: x", number = 5, state = "OPEN")
        val gitHub = answering(listPage(open, fork, other, hasNext = true) + listPage(titled, closed))
        gitHub.reader().unmergedPullsOf("ABC-12").known() shouldBe listOf(1, 2)
        val words = gitHub.calls.single()
        words.shouldContainInOrder("gh", "api", "graphql", "--paginate")
        words.shouldContainInOrder("owner=example-owner", "repo=example-repo")
        words.last() shouldContain "states: [OPEN, CLOSED]"
    }

    test("a repository without unmerged pull requests has none of the ticket") {
        answering(listPage()).reader().unmergedPullsOf("ABC-12").known().shouldBeEmpty()
    }

    test("a list of unmerged pull requests that is not complete is no answer") {
        val noRepository = """{"data":{"repository":null}}"""
        val noPages = listPage().replace("false", "null")
        (unreadable + noRepository + noPages + listPage().dropLast(1) + listPage("null")).forEach {
            answering(it).reader().unmergedPullsOf("ABC-12").missing()
        }
        answering(listPage(hasNext = true)).reader().unmergedPullsOf("ABC-12").missing() shouldContain
            "a page of the pull requests is missing"
        val failed = FakeGitHub { Outcome(1, listPage(), "HTTP 502\n") }
        failed.reader().unmergedPullsOf("ABC-12").missing() shouldBe "HTTP 502"
    }

    test("a repository without pull requests has none") {
        answering("[]\n").reader().openPullRequests().known().shouldBeEmpty()
    }

    test("an open pull request of a branch counts before a merged one and that before a closed one") {
        val states = listOf("CLOSED", "CLOSED", "MERGED", "MERGED", "OPEN", "OPEN")
        val all = states.mapIndexed { index, state -> listed(number = index, state = state) }

        fun newest(count: Int): Int? =
            answering("[${all.take(count).joinToString(",")}]").reader().currentOf("dispatch/abc-1-x").known()?.number
        newest(6) shouldBe 4
        newest(4) shouldBe 2
        newest(2) shouldBe 0
        newest(0) shouldBe null
    }

    test("a fork with a branch of the same name does not count") {
        val gitHub = answering("[${listed(number = 8, state = "OPEN", fork = true)},${listed(number = 7)}]")
        gitHub.reader().currentOf("dispatch/abc-1-x").known()?.number shouldBe 7
        gitHub.calls.single().shouldContainInOrder("--head", "dispatch/abc-1-x", "--state", "all")
        answering("[${listed(fork = true)}]").reader().currentOf("dispatch/abc-1-x").known() shouldBe null
    }

    test("the numbers of a ticket are those of every pull request with a branch of the ticket, without forks") {
        val branches =
            listOf("dispatch/abc-1-x", "dispatch/abc-1-y", "dispatch/abc-10-x", "x/abc-1-x", "dispatch/abc-1")
        val all = branches.mapIndexed { index, branch -> listed(number = index, branch = branch) }
        val gitHub =
            answering("[${(all + listed(number = 9, branch = "dispatch/abc-1-z", fork = true)).joinToString(",")}]")
        gitHub.reader().numbersOf("ABC-1").known() shouldBe listOf(0, 1)
        gitHub.calls.single().shouldContainInOrder("--state", "all", "--search", "head:dispatch/abc-1-")
        failing().reader().numbersOf("ABC-1").missing() shouldBe "HTTP 502: Bad Gateway"
    }

    test("a failed request is no answer to which pull request a branch has") {
        failing().reader().currentOf("dispatch/abc-1-x").missing() shouldBe "HTTP 502: Bad Gateway"
    }

    test("a state that GitHub adds later is no answer") {
        val reason = answering("[${listed(state = "QUEUED")}]").reader().openPullRequests().missing()
        reason shouldContain "QUEUED"
        reason shouldNotContain "headRefName"
    }

    test("the last push of a branch is the newest activity") {
        val gitHub = answering("""[{"timestamp":"2026-01-02T03:00:00Z","activity_type":"push"}]""")
        gitHub.reader().lastPush("dispatch/abc-1-x").known() shouldBe Instant.parse("2026-01-02T03:00:00Z")
        gitHub.calls.single().shouldContainInOrder(
            "gh", "api", "-X", "GET", "repos/example-owner/example-repo/activity",
            "-f", "ref=refs/heads/dispatch/abc-1-x", "-F", "per_page=1",
        )
    }

    test("a branch without activity has no last push") {
        answering("[]").reader().lastPush("b").known() shouldBe null
    }

    test("an unreadable activity is no answer about the last push") {
        (unreadable + """[{"timestamp":"yesterday"}]""").forEach {
            withClue(it) { answering(it).reader().lastPush("b").missing() }
        }
        failing().reader().lastPush("b").missing() shouldBe "HTTP 502: Bad Gateway"
    }
})
