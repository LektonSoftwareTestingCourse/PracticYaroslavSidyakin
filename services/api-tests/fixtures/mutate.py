import argparse
import json
from pathlib import Path


LOGGER_BEFORE = '''        Optional<Transaction> existingTransaction = transactionRepository.findById(request.id());
        if (existingTransaction.isPresent()) {
            return existingTransactionResult(existingTransaction.get(), request);
        }

        Transaction savedTransaction;
        try {
            savedTransaction = transactionRepository.saveAndFlush(transactionMapper.toEntity(request));
        } catch (DataIntegrityViolationException exception) {
            log.warn("Data integrity violation while storing transaction: id={}",
                    request.id(),
                    exception);
            return transactionRepository.findById(request.id())
                    .map(transaction -> existingTransactionResult(transaction, request))
                    .orElseThrow(() -> exception);
        }'''

LOGGER_AFTER = '''        Optional<Transaction> existingTransaction = Optional.empty();
        if (existingTransaction.isPresent()) {
            return existingTransactionResult(existingTransaction.get(), request);
        }

        Transaction savedTransaction;
        try {
            savedTransaction = transactionRepository.saveAndFlush(transactionMapper.toEntity(request));
        } catch (DataIntegrityViolationException exception) {
            throw exception;
        }'''

MUTATIONS = {
    "auth-code-format": {
        "service": "authorization",
        "profile": "authorization",
        "file": "services/authorization/src/main/java/com/processing/authorization/services/AuthServiceImpl.java",
        "before": "        return new String(buf, StandardCharsets.US_ASCII);",
        "after": "        return new String(buf, StandardCharsets.US_ASCII).substring(0, 5);",
    },
    "success-code": {
        "service": "authorization",
        "profile": "authorization",
        "file": "services/common/src/main/java/com/processing/common/dto/authorization/AuthorizationResponse.java",
        "before": '    public static final String CODE_APPROVED = "00";',
        "after": '    public static final String CODE_APPROVED = "99";',
    },
    "logger-dedup": {
        "service": "transaction-logger",
        "profile": "transaction-logger",
        "file": "services/transaction-logger/src/main/java/com/processing/transactionlogger/service/TransactionService.java",
        "before": LOGGER_BEFORE,
        "after": LOGGER_AFTER,
    },
}


def mutate(root, mutation_id):
    root = root.resolve()
    repository = Path(__file__).resolve().parents[3]
    if root == repository:
        raise ValueError("Mutation requires a separate source copy, not the working repository")
    if not (root / "services/pom.xml").is_file():
        raise ValueError("Source copy must contain services/pom.xml")

    mutation = MUTATIONS[mutation_id]
    target = root / mutation["file"]
    if not target.resolve().is_relative_to(root):
        raise ValueError("Mutation target must belong to the source copy")
    source = target.read_text(encoding="utf-8")
    count = source.count(mutation["before"])
    if count != 1:
        raise ValueError(f"Expected exactly one mutation fragment in {mutation['file']}, found {count}")
    target.write_text(source.replace(mutation["before"], mutation["after"], 1), encoding="utf-8")
    return {
        "mutation": mutation_id,
        "service": mutation["service"],
        "profile": mutation["profile"],
        "file": mutation["file"],
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("root", type=Path)
    parser.add_argument("mutation", choices=tuple(MUTATIONS))
    arguments = parser.parse_args()
    try:
        print(json.dumps(mutate(arguments.root, arguments.mutation), ensure_ascii=False))
    except (OSError, ValueError) as error:
        parser.error(str(error))


if __name__ == "__main__":
    main()
