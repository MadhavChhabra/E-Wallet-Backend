package com.ewallet.service;

import com.ewallet.dto.mapper.BankAccountRequestMapper;
import com.ewallet.dto.mapper.BankAccountResponseMapper;
import com.ewallet.dto.request.BankAccountRequest;
import com.ewallet.dto.request.TransactionRequest;
import com.ewallet.dto.response.BankAccountResponse;
import com.ewallet.dto.response.CommandResponse;
import com.ewallet.exception.ConcurrentOperationException;
import com.ewallet.exception.ElementAlreadyExistsException;
import com.ewallet.exception.InsufficientFundsException;
import com.ewallet.exception.NoSuchElementFoundException;
import com.ewallet.model.BankAccount;
import com.ewallet.model.OperationType;
import com.ewallet.model.Type;
import com.ewallet.repository.BankAccountRepository;
import com.ewallet.security.CurrentUserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.text.WordUtils;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;

import static com.ewallet.common.Constants.*;

@Slf4j(topic = "BankAccountService")
@Service
@RequiredArgsConstructor
public class BankAccountService {

    private final BankAccountRepository bankAccountRepository;
    private final TransactionService transactionService;
    private final BankAccountRequestMapper bankAccountRequestMapper;
    private final BankAccountResponseMapper bankAccountResponseMapper;
    private final TypeService typeService;
    private final CurrentUserService currentUserService;
    private final IdempotencyService idempotencyService;
    private final RateLimitService rateLimitService;

    @Transactional(readOnly = true)
    public BankAccountResponse findById(long id) {
        BankAccount account = bankAccountRepository.findByIdWithUser(id)
                .orElseThrow(() -> new NoSuchElementFoundException(NOT_FOUND_BankAccount));
        assertAccountOwnedByCurrentUser(account);
        return bankAccountResponseMapper.toDto(account);
    }

    @Transactional(readOnly = true)
    public BankAccountResponse findByIban(String iban) {
        BankAccount account = bankAccountRepository.findByIbanWithUser(iban)
                .filter(found -> !found.getUser().isClosed())
                .orElseThrow(() -> new NoSuchElementFoundException(NOT_FOUND_BankAccount));
        assertAccountOwnedByCurrentUser(account);
        return bankAccountResponseMapper.toDto(account);
    }

    @Transactional(readOnly = true)
    public List<BankAccountResponse> findByUserId(long userId) {
        currentUserService.assertUserIdMatchesCurrentUser(userId);
        return bankAccountRepository.findByUserId(userId).stream()
                .map(bankAccountResponseMapper::toDto)
                .toList();
    }

    @Transactional(readOnly = true)
    public Page<BankAccountResponse> findAllForCurrentUser(Pageable pageable) {
        return bankAccountRepository.findByUserId(currentUserService.getCurrentUserId(), pageable)
                .map(bankAccountResponseMapper::toDto);
    }

    /**
     * Opens an account for the current user. It always opens empty: money arrives only through a
     * top-up or a transfer, never through the request body.
     */
    @Transactional
    public CommandResponse create(BankAccountRequest request) {
        return open(request, BigDecimal.ZERO);
    }

    /**
     * Server-side seeding only (the one-click demo): opens an account with a balance the server
     * chose, recorded as an INITIAL_DEPOSIT so reconciliation still balances. No controller calls
     * this, so no client can pick its own balance.
     */
    @Transactional
    public CommandResponse createWithOpeningBalance(BankAccountRequest request, BigDecimal openingBalance) {
        if (openingBalance == null || openingBalance.signum() < 0) {
            throw new IllegalArgumentException("Opening balance must be zero or more");
        }
        return open(request, openingBalance);
    }

    private CommandResponse open(BankAccountRequest request, BigDecimal openingBalance) {
        currentUserService.assertUserIdMatchesCurrentUser(request.getUserId());

        if (bankAccountRepository.existsByIbanIgnoreCase(request.getIban())) {
            throw new ElementAlreadyExistsException(ALREADY_EXISTS_BankAccount_iban);
        }
        if (bankAccountRepository.existsByUserIdAndNameIgnoreCase(request.getUserId(), request.getName())) {
            throw new ElementAlreadyExistsException(ALREADY_EXISTS_BankAccount_NAME);
        }

        BankAccount bankAccount = bankAccountRequestMapper.toEntity(request);
        bankAccount.setBalance(openingBalance);
        bankAccountRepository.save(bankAccount);
        log.info(CREATED_BankAccount, bankAccount.getIban(), bankAccount.getName(), bankAccount.getBalance());

        Long openingTxId = null;
        if (openingBalance.signum() > 0) {
            TransactionRequest opening = new TransactionRequest();
            opening.setAmount(openingBalance);
            opening.setDescription("Initial balance");
            opening.setFromBankAccountIban(bankAccount.getIban());
            opening.setToBankAccountIban(bankAccount.getIban());
            openingTxId = transactionService.create(opening, bankAccount, bankAccount,
                    typeService.getReferenceById(1L), OperationType.INITIAL_DEPOSIT).getId();
        }

        auditLog("CREATE_ACCOUNT", bankAccount.getIban(), bankAccount.getIban(), openingBalance, openingTxId);

        return CommandResponse.builder().id(bankAccount.getId()).build();
    }

    @Transactional
    public CommandResponse transferFunds(TransactionRequest request, String idempotencyKey) {
        return idempotencyService.execute(
                idempotencyKey,
                currentUserService.getCurrentUserId(),
                "TRANSFER",
                hashRequest(request),
                () -> {
                    checkMoneyOperationRateLimit();
                    return doTransferFunds(request);
                });
    }

    @Transactional
    public CommandResponse addFunds(TransactionRequest request, String idempotencyKey) {
        return idempotencyService.execute(
                idempotencyKey,
                currentUserService.getCurrentUserId(),
                "DEPOSIT",
                hashRequest(request),
                () -> {
                    checkMoneyOperationRateLimit();
                    return doAddFunds(request);
                });
    }

    /**
     * Credits a wallet from a successfully verified external top-up (e.g. a
     * Razorpay payment). Ownership of the target account is enforced, and the
     * operation is made idempotent on the payment reference so a duplicated
     * gateway callback cannot credit the wallet twice.
     */
    @Transactional
    public CommandResponse topUp(String iban, BigDecimal amount, String idempotencyKey) {
        return idempotencyService.execute(
                idempotencyKey,
                currentUserService.getCurrentUserId(),
                "TOPUP",
                IdempotencyService.hashTransactionRequest(iban, iban, amount.toPlainString(), 0L),
                () -> doTopUp(iban, amount, true));
    }

    /**
     * Credits a wallet from a trusted server-side event (e.g. a verified Razorpay
     * webhook) where there is no authenticated user in context. Ownership was
     * already bound when the payment order was created, so it is not re-checked
     * here; the caller supplies the owning user id for idempotency and audit.
     */
    @Transactional
    public CommandResponse systemTopUp(String iban, BigDecimal amount, String idempotencyKey, Long userId) {
        return idempotencyService.execute(
                idempotencyKey,
                userId,
                "TOPUP",
                IdempotencyService.hashTransactionRequest(iban, iban, amount.toPlainString(), 0L),
                () -> doTopUp(iban, amount, false));
    }

    @Transactional
    public CommandResponse withdrawFunds(TransactionRequest request, String idempotencyKey) {
        return idempotencyService.execute(
                idempotencyKey,
                currentUserService.getCurrentUserId(),
                "WITHDRAW",
                hashRequest(request),
                () -> {
                    checkMoneyOperationRateLimit();
                    return doWithdrawFunds(request);
                });
    }

    @Transactional
    public CommandResponse update(BankAccountRequest request) {
        currentUserService.assertUserIdMatchesCurrentUser(request.getUserId());

        BankAccount foundAccount = bankAccountRepository.findByIdWithUser(request.getId())
                .orElseThrow(() -> new NoSuchElementFoundException(NOT_FOUND_BankAccount));
        assertAccountOwnedByCurrentUser(foundAccount);

        // Only the name is editable. The IBAN identifies the account in every past transaction,
        // and the balance changes only through money operations.
        if (!request.getIban().equalsIgnoreCase(foundAccount.getIban())) {
            throw new IllegalArgumentException("An account's IBAN cannot be changed");
        }
        if (!request.getName().equalsIgnoreCase(foundAccount.getName())
                && bankAccountRepository.existsByUserIdAndNameIgnoreCase(request.getUserId(), request.getName())) {
            throw new ElementAlreadyExistsException(ALREADY_EXISTS_BankAccount_NAME);
        }

        // Change the loaded (managed) entity rather than saving a fresh copy built from the
        // request: the copy had no @Version, so save() tried to persist it as new and failed.
        foundAccount.setName(WordUtils.capitalizeFully(request.getName()));
        saveAccounts(foundAccount);
        log.info(UPDATED_BankAccount, foundAccount.getIban(), foundAccount.getName(), foundAccount.getBalance());
        return CommandResponse.builder().id(foundAccount.getId()).build();
    }

    @Transactional
    public void deleteById(long id) {
        BankAccount bankAccount = bankAccountRepository.findByIdWithUser(id)
                .orElseThrow(() -> new NoSuchElementFoundException(NOT_FOUND_BankAccount));
        assertAccountOwnedByCurrentUser(bankAccount);
        bankAccountRepository.delete(bankAccount);
        log.info(DELETED_BankAccount, bankAccount.getIban(), bankAccount.getName(), bankAccount.getBalance());
    }

    BankAccount getByIban(String iban) {
        return bankAccountRepository.findByIban(iban)
                .orElseThrow(() -> new NoSuchElementFoundException(NOT_FOUND_BankAccount));
    }

    private CommandResponse doTransferFunds(TransactionRequest request) {
        validateAmount(request.getAmount());
        validateDifferentAccounts(request.getFromBankAccountIban(), request.getToBankAccountIban());

        String fromIban = request.getFromBankAccountIban();
        String toIban = request.getToBankAccountIban();

        // Lock both rows in IBAN order, whatever the transfer direction, so two opposite
        // transfers can never wait on each other (no circular wait, so no deadlock).
        boolean fromFirst = normalizeIban(fromIban).compareTo(normalizeIban(toIban)) < 0;
        BankAccount first = findByIbanForUpdate(fromFirst ? fromIban : toIban);
        BankAccount second = findByIbanForUpdate(fromFirst ? toIban : fromIban);
        BankAccount fromAccount = fromFirst ? first : second;
        BankAccount toAccount = fromFirst ? second : first;

        assertAccountOwnedByCurrentUser(fromAccount);
        if (toAccount.getUser().isClosed()) {
            // Money sent here could never be used or returned.
            throw new NoSuchElementFoundException(NOT_FOUND_BankAccount);
        }

        if (fromAccount.getBalance().compareTo(request.getAmount()) < 0) {
            throw new InsufficientFundsException(FUNDS_CANNOT_BELOW_ZERO);
        }

        fromAccount.setBalance(fromAccount.getBalance().subtract(request.getAmount()));
        toAccount.setBalance(toAccount.getBalance().add(request.getAmount()));

        saveAccounts(fromAccount, toAccount);
        log.info(UPDATED_BankAccount_BALANCES, fromAccount.getBalance(), toAccount.getBalance());

        Type type = typeService.getReferenceById(request.getTypeId());
        CommandResponse txResponse = transactionService.create(
                request, fromAccount, toAccount, type, OperationType.TRANSFER);

        auditLog("TRANSFER", fromAccount.getIban(), toAccount.getIban(),
                request.getAmount(), txResponse.getId());

        return txResponse;
    }

    private CommandResponse doAddFunds(TransactionRequest request) {
        validateAmount(request.getAmount());

        BankAccount toAccount = findByIbanForUpdate(request.getToBankAccountIban());
        assertAccountOwnedByCurrentUser(toAccount);

        toAccount.setBalance(toAccount.getBalance().add(request.getAmount()));
        saveAccounts(toAccount);
        log.info(UPDATED_BankAccount_BALANCE, toAccount.getBalance());

        Type type = typeService.getReferenceById(request.getTypeId());
        CommandResponse txResponse = transactionService.create(
                request, toAccount, toAccount, type, OperationType.DEPOSIT);

        auditLog("DEPOSIT", toAccount.getIban(), toAccount.getIban(),
                request.getAmount(), txResponse.getId());

        return txResponse;
    }

    private CommandResponse doTopUp(String iban, BigDecimal amount, boolean checkOwnership) {
        validateAmount(amount);

        BankAccount toAccount = findByIbanForUpdate(iban);
        if (checkOwnership) {
            assertAccountOwnedByCurrentUser(toAccount);
        }

        toAccount.setBalance(toAccount.getBalance().add(amount));
        saveAccounts(toAccount);
        log.info(UPDATED_BankAccount_BALANCE, toAccount.getBalance());

        TransactionRequest txRequest = new TransactionRequest();
        txRequest.setAmount(amount);
        txRequest.setDescription("Wallet top-up via Razorpay");
        txRequest.setFromBankAccountIban(iban);
        txRequest.setToBankAccountIban(iban);

        Type type = typeService.getByName("Top Up");
        CommandResponse txResponse = transactionService.create(
                txRequest, toAccount, toAccount, type, OperationType.DEPOSIT);

        auditLog("TOPUP", iban, iban, amount, txResponse.getId());

        return txResponse;
    }

    private CommandResponse doWithdrawFunds(TransactionRequest request) {
        validateAmount(request.getAmount());

        BankAccount fromAccount = findByIbanForUpdate(request.getFromBankAccountIban());
        assertAccountOwnedByCurrentUser(fromAccount);

        if (fromAccount.getBalance().compareTo(request.getAmount()) < 0) {
            throw new InsufficientFundsException(FUNDS_CANNOT_BELOW_ZERO);
        }

        fromAccount.setBalance(fromAccount.getBalance().subtract(request.getAmount()));
        saveAccounts(fromAccount);
        log.info(UPDATED_BankAccount_BALANCE, fromAccount.getBalance());

        Type type = typeService.getReferenceById(request.getTypeId());
        CommandResponse txResponse = transactionService.create(
                request, fromAccount, fromAccount, type, OperationType.WITHDRAW);

        auditLog("WITHDRAW", fromAccount.getIban(), fromAccount.getIban(),
                request.getAmount(), txResponse.getId());

        return txResponse;
    }

    private BankAccount findByIbanForUpdate(String iban) {
        return bankAccountRepository.findByIbanForUpdate(iban)
                .orElseThrow(() -> new NoSuchElementFoundException(NOT_FOUND_BankAccount));
    }

    private void assertAccountOwnedByCurrentUser(BankAccount account) {
        if (!account.getUser().getId().equals(currentUserService.getCurrentUserId())) {
            throw new AccessDeniedException("You do not have access to this account");
        }
    }

    private void checkMoneyOperationRateLimit() {
        rateLimitService.checkTransferLimit("user:" + currentUserService.getCurrentUserId());
    }

    private String hashRequest(TransactionRequest request) {
        return IdempotencyService.hashTransactionRequest(
                request.getFromBankAccountIban(),
                request.getToBankAccountIban(),
                request.getAmount().toPlainString(),
                request.getTypeId());
    }

    private void validateAmount(BigDecimal amount) {
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Amount must be greater than zero");
        }
    }

    private void validateDifferentAccounts(String fromIban, String toIban) {
        if (fromIban.equalsIgnoreCase(toIban)) {
            throw new IllegalArgumentException("Cannot transfer to the same account");
        }
    }

    // Request IBANs arrive as the client typed them, and MySQL matches them case-insensitively,
    // so "de89..." and "DE89..." lock the same row. Compare one form to get one lock order.
    private String normalizeIban(String iban) {
        return iban.trim().toUpperCase(Locale.ROOT);
    }

    private void saveAccounts(BankAccount... accounts) {
        try {
            bankAccountRepository.saveAll(List.of(accounts));
        } catch (OptimisticLockingFailureException e) {
            throw new ConcurrentOperationException("Account was modified concurrently, please retry");
        }
    }

    private void auditLog(String operation, String fromIban, String toIban,
                          BigDecimal amount, Long transactionId) {
        log.info("AUDIT operation={} fromIban={} toIban={} amount={} transactionId={} userId={}",
                operation, fromIban, toIban, amount, transactionId, currentUserService.getCurrentUserId());
    }
}
