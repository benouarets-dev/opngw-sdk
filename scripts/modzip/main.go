// Command modzip builds the zip of the Go module github.com/benouarets-dev/opngw-sdk the way the
// Go proxy does (git archive, then golang.org/x/mod/zip), and fails when it holds anything but
// Go sources, go.mod, go.sum, README.md and LICENSE (files under testdata/ are allowed too). It
// also checks that the directories of other languages and tools (js/, python/, rust/, docs/, …) keep
// their stub go.mod, which is what leaves them out of the zip.
//
//	go run ./modzip -repo ..            # the working tree as it would be committed
//	go run ./modzip -repo .. -rev HEAD  # a committed revision
//
// Without -rev it archives a tree built from the working tree with a throwaway index
// (`git add -A` honors .gitignore and .git/info/exclude), so a check before a commit sees what
// the commit will contain.
package main

import (
	"archive/zip"
	"bytes"
	"flag"
	"fmt"
	"os"
	"os/exec"
	"path"
	"path/filepath"
	"sort"
	"strings"

	"golang.org/x/mod/module"
	modzip "golang.org/x/mod/zip"
)

const modulePath = "github.com/benouarets-dev/opngw-sdk"

// stubbed are the directories with other languages and tools: each carries a go.mod of its own
// (module <modulePath>/<dir>), which leaves it out of the module zip.
var stubbed = []string{"dev", "docs", "integration", "js", "objects", "python", "rust", "scripts"}

func main() {
	repo := flag.String("repo", ".", "root of the git repository")
	rev := flag.String("rev", "", "revision to archive (default: the working tree)")
	verbose := flag.Bool("v", false, "list the files of the zip")
	flag.Parse()

	root, err := filepath.Abs(*repo)
	if err != nil {
		fail(err)
	}
	if err := checkStubs(root); err != nil {
		fail(err)
	}
	revision := *rev
	if revision == "" {
		revision, err = workingTree(root)
		if err != nil {
			fail(err)
		}
	}

	vcsRoot, cleanup, err := plainRepo(root, &revision)
	if err != nil {
		fail(err)
	}
	defer cleanup()

	var buf bytes.Buffer
	version := module.Version{Path: modulePath, Version: "v0.0.0"}
	if err := modzip.CreateFromVCS(&buf, version, vcsRoot, revision, ""); err != nil {
		fail(err)
	}
	reader, err := zip.NewReader(bytes.NewReader(buf.Bytes()), int64(buf.Len()))
	if err != nil {
		fail(err)
	}
	prefix := version.Path + "@" + version.Version + "/"
	var names, unexpected []string
	for _, f := range reader.File {
		name := strings.TrimPrefix(f.Name, prefix)
		names = append(names, name)
		if !allowed(name) || underStub(name) {
			unexpected = append(unexpected, name)
		}
	}
	sort.Strings(names)
	if *verbose {
		for _, n := range names {
			fmt.Println(n)
		}
	}
	if len(unexpected) > 0 {
		fmt.Fprintf(os.Stderr, "the module zip holds files that are not Go sources or allowed metadata:\n  %s\n"+
			"give their directory a go.mod of its own or mark them export-ignore in .gitattributes\n",
			strings.Join(unexpected, "\n  "))
		os.Exit(1)
	}
	fmt.Printf("module zip: %d files, %d bytes, Go sources and metadata only\n", len(names), buf.Len())
}

// checkStubs makes sure every stubbed directory has its go.mod with the expected module path.
func checkStubs(root string) error {
	for _, dir := range stubbed {
		data, err := os.ReadFile(filepath.Join(root, dir, "go.mod"))
		if err != nil {
			return fmt.Errorf("%s/ needs a go.mod of its own to stay out of the module zip: %w", dir, err)
		}
		want := "module " + modulePath + "/" + dir
		found := false
		for _, line := range strings.Split(string(data), "\n") {
			if strings.TrimSpace(line) == want {
				found = true
			}
		}
		if !found {
			return fmt.Errorf("%s/go.mod does not declare %q", dir, want)
		}
	}
	return nil
}

func underStub(name string) bool {
	for _, dir := range stubbed {
		if strings.HasPrefix(name, dir+"/") {
			return true
		}
	}
	return false
}

func allowed(name string) bool {
	switch name {
	case "go.mod", "go.sum", "README.md", "LICENSE":
		return true
	}
	if strings.HasPrefix(name, "testdata/") || strings.Contains(name, "/testdata/") {
		return true
	}
	return path.Ext(name) == ".go"
}

// workingTree writes the working tree (tracked and untracked files, without ignored ones) as a
// git tree object through a temporary index and returns its id; the real index is untouched.
func workingTree(root string) (string, error) {
	index, err := os.CreateTemp("", "modzip-index-*")
	if err != nil {
		return "", err
	}
	index.Close()
	os.Remove(index.Name()) // git creates it; an empty file is not a valid index
	defer os.Remove(index.Name())
	env := append(os.Environ(), "GIT_INDEX_FILE="+index.Name())
	run := func(args ...string) (string, error) {
		cmd := exec.Command("git", args...)
		cmd.Dir = root
		cmd.Env = env
		var stderr bytes.Buffer
		cmd.Stderr = &stderr
		out, err := cmd.Output()
		if err != nil {
			return "", fmt.Errorf("git %s: %w: %s", strings.Join(args, " "), err, stderr.String())
		}
		return strings.TrimSpace(string(out)), nil
	}
	if _, err := run("add", "-A", "."); err != nil {
		return "", err
	}
	return run("write-tree")
}

// plainRepo returns a directory whose .git holds root's objects. x/mod only accepts a repository
// whose git dir is <dir>/.git, which a linked worktree's is not (its .git is a file); for one it
// makes a throwaway repository that borrows the objects (alternates) and resolves revision to an
// object id there, so the archive is the same.
func plainRepo(root string, revision *string) (string, func(), error) {
	git := func(args ...string) (string, error) {
		cmd := exec.Command("git", args...)
		cmd.Dir = root
		var stderr bytes.Buffer
		cmd.Stderr = &stderr
		out, err := cmd.Output()
		if err != nil {
			return "", fmt.Errorf("git %s: %w: %s", strings.Join(args, " "), err, stderr.String())
		}
		return strings.TrimSpace(string(out)), nil
	}
	gitDir, err := git("rev-parse", "--absolute-git-dir")
	if err != nil {
		return "", nil, err
	}
	if gitDir == filepath.Join(root, ".git") {
		return root, func() {}, nil
	}
	common, err := git("rev-parse", "--path-format=absolute", "--git-common-dir")
	if err != nil {
		return "", nil, err
	}
	id, err := git("rev-parse", "--verify", *revision+"^{object}")
	if err != nil {
		return "", nil, err
	}
	tmp, err := os.MkdirTemp("", "modzip-repo-*")
	if err != nil {
		return "", nil, err
	}
	cleanup := func() { os.RemoveAll(tmp) }
	init := exec.Command("git", "init", "-q", tmp)
	if out, err := init.CombinedOutput(); err != nil {
		cleanup()
		return "", nil, fmt.Errorf("git init: %w: %s", err, out)
	}
	alternates := filepath.Join(tmp, ".git", "objects", "info", "alternates")
	if err := os.WriteFile(alternates, []byte(filepath.Join(common, "objects")+"\n"), 0o644); err != nil {
		cleanup()
		return "", nil, err
	}
	*revision = id
	return tmp, cleanup, nil
}

func fail(err error) {
	fmt.Fprintln(os.Stderr, "modzip:", err)
	os.Exit(1)
}
